package org.ggp.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Server-side catalog aggregator and single-request game bundle builder.
 *
 * <ul>
 *   <li>Serves {@code GET /api/catalog} pre-merged across Base, Dresden, and Stanford
 *       and ranked by an interestingness metric with light family de-clumping.</li>
 *   <li>Serves {@code GET /api/game/{repo}/{key}} returning enriched metadata, description,
 *       rulesheet, stylesheet, and similar games in one HTTP round trip.</li>
 * </ul>
 */
public final class GameCatalogService {
    private static final Logger LOG = LoggerFactory.getLogger(GameCatalogService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration STATS_TTL = Duration.ofMinutes(15);
    private static final Set<String> VARIANT_MODIFIERS = Set.of(
        "suicide", "parallel", "serial", "large", "larger", "small", "tiny",
        "walls", "holes", "pie", "zerosum", "noops", "3d"
    );
    private static final Pattern CAMEL_BOUNDARY = Pattern.compile("([a-z])([A-Z])");
    private static final Pattern ALPHA_TOKENS = Pattern.compile("[a-z0-9]+");

    private final BaseGameStore baseStore;
    private final DatastoreGameStore dresdenStore;
    private final DatastoreGameStore stanfordStore;
    private final GameSimilarityIndex similarityIndex;
    private final String statsUrl;
    private final HttpClient httpClient;
    private final AtomicBoolean refreshingStats = new AtomicBoolean(false);

    private volatile StatsSnapshot statsSnapshot = StatsSnapshot.empty();
    private volatile CatalogSnapshot catalogSnapshot;

    private record StatsSnapshot(
        Instant loadedAt,
        Map<String, double[]> averageMoves,
        Map<String, double[]> roleCorrelationWithSkill,
        Map<String, double[]> agonScaledDifficulty
    ) {
        static StatsSnapshot empty() {
            return new StatsSnapshot(Instant.EPOCH, Map.of(), Map.of(), Map.of());
        }
    }

    private record CatalogSnapshot(
        Instant dresdenLoadedAt,
        Instant stanfordLoadedAt,
        Instant statsLoadedAt,
        byte[] jsonBytes
    ) {}

    private record ScoredEntry(
        GameDocument doc,
        JsonNode metaNode,
        int matches,
        double avgMoves,
        Double meanSkill,
        Double balance,
        double interestScore,
        String familyStem
    ) {}

    public GameCatalogService(
        BaseGameStore baseStore,
        DatastoreGameStore dresdenStore,
        DatastoreGameStore stanfordStore,
        GameSimilarityIndex similarityIndex,
        String statsUrl
    ) {
        this.baseStore = baseStore;
        this.dresdenStore = dresdenStore;
        this.stanfordStore = stanfordStore;
        this.similarityIndex = similarityIndex;
        this.statsUrl = statsUrl == null ? "" : statsUrl.trim();
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();
    }

    public void warmAsync() {
        refreshStatsAsync();
        Thread t = new Thread(() -> {
            try {
                getCatalogJson();
            } catch (Exception e) {
                LOG.warn("Catalog warmup failed: {}", e.getMessage());
            }
        }, "ggp-catalog-warmup");
        t.setDaemon(true);
        t.start();
    }

    public byte[] getCatalogJson() {
        maybeRefreshStatsAsync();
        Instant dresdenAt = dresdenStore != null ? dresdenStore.snapshotLoadedAt() : Instant.EPOCH;
        Instant stanfordAt = stanfordStore != null ? stanfordStore.snapshotLoadedAt() : Instant.EPOCH;
        Instant statsAt = statsSnapshot.loadedAt();

        CatalogSnapshot current = catalogSnapshot;
        if (current != null
            && current.dresdenLoadedAt().equals(dresdenAt)
            && current.stanfordLoadedAt().equals(stanfordAt)
            && current.statsLoadedAt().equals(statsAt)) {
            return current.jsonBytes();
        }
        synchronized (this) {
            dresdenAt = dresdenStore != null ? dresdenStore.snapshotLoadedAt() : Instant.EPOCH;
            stanfordAt = stanfordStore != null ? stanfordStore.snapshotLoadedAt() : Instant.EPOCH;
            StatsSnapshot stats = statsSnapshot;
            statsAt = stats.loadedAt();
            current = catalogSnapshot;
            if (current != null
                && current.dresdenLoadedAt().equals(dresdenAt)
                && current.stanfordLoadedAt().equals(stanfordAt)
                && current.statsLoadedAt().equals(statsAt)) {
                return current.jsonBytes();
            }
            CatalogSnapshot rebuilt = buildCatalogSnapshot(dresdenAt, stanfordAt, stats);
            catalogSnapshot = rebuilt;
            return rebuilt.jsonBytes();
        }
    }

    public Optional<byte[]> getGameBundleJson(String repo, String gameKey, int similarLimit) throws IOException {
        if (repo == null || gameKey == null || repo.isBlank() || gameKey.isBlank()) {
            return Optional.empty();
        }
        String normRepo = repo.toLowerCase(Locale.ROOT);
        Optional<BaseGameStore.ResourceResponse> metaResp = readRepoResource(normRepo, "/games/" + gameKey + "/");
        if (metaResp.isEmpty()) {
            return Optional.empty();
        }

        JsonNode meta = MAPPER.readTree(metaResp.get().bytes());
        String descFile = meta.path("description").asText("");
        String rulesFile = meta.path("rulesheet").asText("");
        String xslFile = meta.path("stylesheet").asText("");

        String descText = descFile.isBlank() ? "" : readTextOrEmpty(normRepo, "/games/" + gameKey + "/" + descFile);
        String rulesText = rulesFile.isBlank() ? "" : readTextOrEmpty(normRepo, "/games/" + gameKey + "/" + rulesFile);
        String xslText = xslFile.isBlank() ? "" : readTextOrEmpty(normRepo, "/games/" + gameKey + "/" + xslFile);

        List<GameSimilarityIndex.SimilarGame> similar = similarityIndex != null
            ? similarityIndex.findSimilar(normRepo, gameKey, similarLimit).orElse(List.of())
            : List.of();

        ObjectNode out = MAPPER.createObjectNode();
        out.put("repo", normRepo);
        out.put("key", gameKey);
        out.set("meta", meta);
        if (!descText.isBlank()) {
            out.put("descriptionText", descText.trim());
        }
        if (!rulesText.isEmpty()) {
            out.put("rulesheetText", rulesText);
        }
        if (!xslText.isEmpty()) {
            out.put("stylesheetText", xslText);
        }
        out.set("similar", MAPPER.valueToTree(similar));
        return Optional.of(MAPPER.writeValueAsBytes(out));
    }

    public record GameSeoInfo(
        String repo,
        String key,
        String gameName,
        String description,
        int numRoles,
        List<String> roleNames,
        String curator,
        boolean hasStylesheet,
        boolean hasUserInterface
    ) {}

    public Optional<GameSeoInfo> getGameSeoInfo(String repoHint, String gameKey) throws IOException {
        if (gameKey == null || gameKey.isBlank()) {
            return Optional.empty();
        }
        String cleanKey = gameKey.trim();
        if (cleanKey.contains("/") || cleanKey.contains("..") || cleanKey.contains("\\")) {
            return Optional.empty();
        }
        String normHint = repoHint == null ? "" : repoHint.trim().toLowerCase(Locale.ROOT);
        List<String> candidates = (!normHint.isEmpty() && !"all".equals(normHint)
            && List.of("base", "dresden", "stanford").contains(normHint))
            ? List.of(normHint, "base", "dresden", "stanford").stream().distinct().toList()
            : List.of("base", "dresden", "stanford");

        for (String repo : candidates) {
            Optional<BaseGameStore.ResourceResponse> metaResp = readRepoResource(repo, "/games/" + cleanKey + "/");
            if (metaResp.isEmpty()) {
                continue;
            }
            JsonNode meta = MAPPER.readTree(metaResp.get().bytes());
            String gameName = meta.path("gameName").asText("").trim();
            if (gameName.isEmpty()) {
                gameName = cleanKey;
            }
            String descFile = meta.path("description").asText("");
            String descText = descFile.isBlank() ? "" : readTextOrEmpty(repo, "/games/" + cleanKey + "/" + descFile).trim();
            int numRoles = meta.path("numRoles").asInt(0);
            List<String> roleNames = new ArrayList<>();
            JsonNode rolesNode = meta.path("roleNames");
            if (rolesNode.isArray()) {
                for (JsonNode r : rolesNode) {
                    if (r.isTextual() && !r.asText().isBlank()) {
                        roleNames.add(r.asText().trim());
                    }
                }
            }
            if (numRoles <= 0 && !roleNames.isEmpty()) {
                numRoles = roleNames.size();
            }
            String curator = meta.path("curator").asText("").trim();
            boolean hasStylesheet = !meta.path("stylesheet").asText("").isBlank();
            boolean hasUserInterface = !meta.path("user_interface").asText("").isBlank();
            return Optional.of(new GameSeoInfo(
                repo,
                cleanKey,
                gameName,
                descText,
                numRoles,
                roleNames,
                curator,
                hasStylesheet,
                hasUserInterface
            ));
        }
        return Optional.empty();
    }

    public byte[] getSitemapXml() {
        StringBuilder xml = new StringBuilder(32_768);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n");
        xml.append("  <url>\n    <loc>https://games.ggp.org/</loc>\n    <priority>1.0</priority>\n  </url>\n");
        try {
            JsonNode root = MAPPER.readTree(getCatalogJson());
            JsonNode games = root.path("games");
            if (games.isArray()) {
                for (JsonNode g : games) {
                    String repo = g.path("repo").asText("").trim();
                    String key = g.path("key").asText("").trim();
                    if (repo.isEmpty() || key.isEmpty()) {
                        continue;
                    }
                    String encRepo = java.net.URLEncoder.encode(repo, StandardCharsets.UTF_8);
                    String encKey = java.net.URLEncoder.encode(key, StandardCharsets.UTF_8);
                    xml.append("  <url>\n    <loc>https://games.ggp.org/?repo=")
                        .append(escapeXml(encRepo))
                        .append("&amp;game=")
                        .append(escapeXml(encKey))
                        .append("</loc>\n    <priority>0.7</priority>\n  </url>\n");
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed generating games sitemap entries: {}", e.getMessage());
        }
        xml.append("</urlset>\n");
        return xml.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String escapeXml(String raw) {
        return raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;");
    }

    private Optional<BaseGameStore.ResourceResponse> readRepoResource(String repo, String subPath) throws IOException {
        return switch (repo) {
            case "base" -> baseStore != null ? baseStore.get(subPath) : Optional.empty();
            case "dresden" -> dresdenStore != null ? dresdenStore.get(subPath) : Optional.empty();
            case "stanford" -> stanfordStore != null ? stanfordStore.get(subPath) : Optional.empty();
            default -> Optional.empty();
        };
    }

    private String readTextOrEmpty(String repo, String subPath) {
        try {
            return readRepoResource(repo, subPath)
                .map(r -> new String(r.bytes(), StandardCharsets.UTF_8))
                .orElse("");
        } catch (IOException e) {
            return "";
        }
    }

    private void maybeRefreshStatsAsync() {
        if (statsUrl.isEmpty()) {
            return;
        }
        Instant loadedAt = statsSnapshot.loadedAt();
        if (loadedAt.equals(Instant.EPOCH) || Duration.between(loadedAt, Instant.now()).compareTo(STATS_TTL) >= 0) {
            refreshStatsAsync();
        }
    }

    private static final int MAX_STATS_RESPONSE_BYTES = 5 * 1024 * 1024;

    private void refreshStatsAsync() {
        if (statsUrl.isEmpty() || !refreshingStats.compareAndSet(false, true)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(statsUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
                HttpResponse<java.io.InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                try (java.io.InputStream in = resp.body()) {
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        byte[] body = readBounded(in, MAX_STATS_RESPONSE_BYTES);
                        if (body == null) {
                            LOG.warn("Overall stats response exceeded {} bytes; ignoring.", MAX_STATS_RESPONSE_BYTES);
                            return;
                        }
                        StatsSnapshot parsed = parseStatsSnapshot(body);
                        statsSnapshot = parsed;
                        LOG.info(
                            "Loaded overall stats for catalog ranking (avgMoves={}, skill={}, diff={})",
                            parsed.averageMoves().size(),
                            parsed.roleCorrelationWithSkill().size(),
                            parsed.agonScaledDifficulty().size()
                        );
                    } else {
                        LOG.warn("Overall stats fetch returned HTTP {}", resp.statusCode());
                    }
                }
            } catch (Exception e) {
                LOG.warn("Overall stats fetch failed: {}", e.getMessage());
            } finally {
                refreshingStats.set(false);
            }
        }, "ggp-catalog-stats-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    private static byte[] readBounded(java.io.InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.min(64 * 1024, maxBytes));
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static StatsSnapshot parseStatsSnapshot(byte[] jsonBytes) throws IOException {
        JsonNode root = MAPPER.readTree(jsonBytes);
        return new StatsSnapshot(
            Instant.now(),
            parseDoubleArrayMap(root.path("averageMoves")),
            parseDoubleArrayMap(root.path("roleCorrelationWithSkill")),
            parseDoubleArrayMap(root.path("agonScaledDifficulty"))
        );
    }

    private static Map<String, double[]> parseDoubleArrayMap(JsonNode node) {
        if (!node.isObject()) {
            return Map.of();
        }
        Map<String, double[]> out = new HashMap<>(node.size() * 2);
        Iterator<Map.Entry<String, JsonNode>> it = node.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode arr = e.getValue();
            if (!arr.isArray() || arr.isEmpty()) {
                continue;
            }
            double[] vals = new double[arr.size()];
            for (int i = 0; i < arr.size(); i++) {
                vals[i] = arr.get(i).isNumber() ? arr.get(i).asDouble() : Double.NaN;
            }
            out.put(e.getKey(), vals);
        }
        return out;
    }

    private CatalogSnapshot buildCatalogSnapshot(Instant dresdenAt, Instant stanfordAt, StatsSnapshot stats) {
        long t0 = System.currentTimeMillis();
        Map<String, JsonNode> metaByKey = new HashMap<>(1024);
        loadMetaMap("base", metaByKey);
        loadMetaMap("dresden", metaByKey);
        loadMetaMap("stanford", metaByKey);

        List<GameDocument> docs = new ArrayList<>(700);
        if (baseStore != null) {
            docs.addAll(baseStore.getGameDocuments());
        }
        if (dresdenStore != null) {
            docs.addAll(dresdenStore.getGameDocuments("dresden"));
        }
        if (stanfordStore != null) {
            docs.addAll(stanfordStore.getGameDocuments("stanford"));
        }

        List<ScoredEntry> entries = new ArrayList<>(docs.size());
        for (GameDocument doc : docs) {
            JsonNode metaNode = metaByKey.get(doc.repo() + ":" + doc.key());
            List<String> candidateUrls = candidateGameUrls(doc.repo(), doc.key(), doc.version());

            int matches = 0;
            double avgMoves = 0.0;
            for (String u : candidateUrls) {
                double[] pair = stats.averageMoves().get(u);
                if (pair != null && pair.length >= 2 && Double.isFinite(pair[1]) && pair[1] > matches) {
                    avgMoves = Double.isFinite(pair[0]) ? pair[0] : 0.0;
                    matches = (int) Math.round(pair[1]);
                }
            }

            Double meanSkill = computeMeanSkill(candidateUrls, stats.roleCorrelationWithSkill());
            Double balance = computeBalance(candidateUrls, stats.agonScaledDifficulty());
            double score = computeInterestScore(doc, matches, avgMoves, meanSkill, balance);
            String family = GameSimilarityIndex.computeFamilyStem(doc.key(), doc.gameName());
            entries.add(new ScoredEntry(doc, metaNode, matches, avgMoves, meanSkill, balance, score, family));
        }

        // First sort by pure interestingness score
        entries.sort(
            Comparator.comparingDouble(ScoredEntry::interestScore).reversed()
                .thenComparing(Comparator.comparingInt(ScoredEntry::matches).reversed())
                .thenComparing(e -> e.doc().gameName(), String.CASE_INSENSITIVE_ORDER)
        );

        // Apply light family de-clumping so distinct iconic classics lead the first screen
        record RankedEntry(ScoredEntry entry, double effectiveScore) {}
        Map<String, Integer> familySeen = new HashMap<>();
        List<RankedEntry> ranked = new ArrayList<>(entries.size());
        for (ScoredEntry entry : entries) {
            String stem = entry.familyStem().isEmpty() ? entry.doc().key().toLowerCase(Locale.ROOT) : entry.familyStem();
            int prior = familySeen.getOrDefault(stem, 0);
            familySeen.put(stem, prior + 1);
            double penalty = Math.min(18.0, prior * 6.5);
            ranked.add(new RankedEntry(entry, entry.interestScore() - penalty));
        }
        ranked.sort(
            Comparator.comparingDouble(RankedEntry::effectiveScore).reversed()
                .thenComparing(Comparator.comparingDouble((RankedEntry r) -> r.entry().interestScore()).reversed())
                .thenComparing(Comparator.comparingInt((RankedEntry r) -> r.entry().matches()).reversed())
                .thenComparing(r -> r.entry().doc().gameName(), String.CASE_INSENSITIVE_ORDER)
        );

        int withVisual = 0;
        int withUi = 0;
        ArrayNode gamesNode = MAPPER.createArrayNode();
        for (int i = 0; i < ranked.size(); i++) {
            ScoredEntry se = ranked.get(i).entry();
            GameDocument d = se.doc();
            if (d.hasStylesheet()) withVisual++;
            if (d.hasHumanUi()) withUi++;

            ObjectNode item = MAPPER.createObjectNode();
            item.put("repo", d.repo());
            item.put("key", d.key());
            item.put("gameName", d.gameName());
            item.put("version", d.version());
            if (d.numRoles() > 0) {
                item.put("numRoles", d.numRoles());
            }
            if (!d.roleNames().isEmpty()) {
                ArrayNode rn = item.putArray("roleNames");
                for (String r : d.roleNames()) {
                    rn.add(r);
                }
            }
            if (se.metaNode() != null) {
                copyIfNonBlank(se.metaNode(), item, "rulesheet");
                copyIfNonBlank(se.metaNode(), item, "stylesheet");
                copyIfNonBlank(se.metaNode(), item, "user_interface");
                copyIfNonBlank(se.metaNode(), item, "description");
                copyIfNonBlank(se.metaNode(), item, "curator");
            }
            if (se.matches() > 0) {
                item.put("matches", se.matches());
            }
            if (se.meanSkill() != null) {
                item.put("skill", Math.round(se.meanSkill() * 100.0) / 100.0);
            }
            item.put("rank", i);
            gamesNode.add(item);
        }

        ObjectNode root = MAPPER.createObjectNode();
        root.put("total", ranked.size());
        root.put("withVisual", withVisual);
        root.put("withUi", withUi);
        root.set("games", gamesNode);

        byte[] bytes;
        try {
            bytes = MAPPER.writeValueAsBytes(root);
        } catch (IOException e) {
            throw new IllegalStateException("Failed serializing catalog JSON", e);
        }
        LOG.info("Built catalog snapshot for {} games in {} ms", ranked.size(), System.currentTimeMillis() - t0);
        return new CatalogSnapshot(dresdenAt, stanfordAt, stats.loadedAt(), bytes);
    }

    private void loadMetaMap(String repo, Map<String, JsonNode> out) {
        try {
            Optional<BaseGameStore.ResourceResponse> resp = readRepoResource(repo, "/games/metadata");
            if (resp.isEmpty()) {
                return;
            }
            JsonNode obj = MAPPER.readTree(resp.get().bytes());
            if (!obj.isObject()) {
                return;
            }
            Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                out.put(repo + ":" + e.getKey(), e.getValue());
            }
        } catch (Exception e) {
            LOG.warn("Could not read metadata map for {}: {}", repo, e.getMessage());
        }
    }

    private static void copyIfNonBlank(JsonNode src, ObjectNode dst, String field) {
        String val = src.path(field).asText("");
        if (!val.isBlank()) {
            dst.put(field, val);
        }
    }

    private static List<String> candidateGameUrls(String repo, String key, int version) {
        String v = "v" + Math.max(0, version);
        if (version > 0) {
            return List.of(
                "http://games.ggp.org/" + repo + "/games/" + key + "/" + v + "/",
                "https://games.ggp.org/" + repo + "/games/" + key + "/" + v + "/",
                "http://games.ggp.org/" + repo + "/games/" + key + "/v0/"
            );
        }
        return List.of(
            "http://games.ggp.org/" + repo + "/games/" + key + "/v0/",
            "https://games.ggp.org/" + repo + "/games/" + key + "/v0/"
        );
    }

    private static Double computeMeanSkill(List<String> urls, Map<String, double[]> skillMap) {
        for (String u : urls) {
            double[] arr = skillMap.get(u);
            if (arr == null) continue;
            double sum = 0.0;
            int cnt = 0;
            for (double v : arr) {
                if (Double.isFinite(v) && v >= -1.0 && v <= 1.0) {
                    sum += v;
                    cnt++;
                }
            }
            if (cnt > 0) {
                return sum / cnt;
            }
        }
        return null;
    }

    private static Double computeBalance(List<String> urls, Map<String, double[]> diffMap) {
        for (String u : urls) {
            double[] arr = diffMap.get(u);
            if (arr == null) continue;
            List<Double> valid = new ArrayList<>(arr.length);
            for (double v : arr) {
                if (Double.isFinite(v) && v >= 0.0 && v <= 1.0) {
                    valid.add(v);
                }
            }
            if (valid.size() >= 2) {
                double min = Double.POSITIVE_INFINITY;
                double max = Double.NEGATIVE_INFINITY;
                for (double v : valid) {
                    if (v < min) min = v;
                    if (v > max) max = v;
                }
                return Math.max(0.0, 1.0 - (max - min) * 2.5);
            }
            if (valid.size() == 1) {
                return Math.max(0.0, 1.0 - Math.abs(valid.get(0) - 0.5) * 2.0);
            }
        }
        return null;
    }

    private static double computeInterestScore(
        GameDocument doc,
        int matches,
        double avgMoves,
        Double meanSkill,
        Double balance
    ) {
        double score = 0.0;
        if (doc.hasHumanUi()) score += 20.0;
        if (doc.hasStylesheet()) score += 12.0;
        if (doc.description() != null && !doc.description().isBlank()) score += 2.0;
        if (matches > 0) {
            score += Math.min(34.0, 3.6 * Math.log1p(matches));
        }
        if (meanSkill != null) {
            score += Math.max(-4.0, Math.min(20.0, meanSkill * 30.0));
        }
        if (balance != null) {
            score += balance * 8.0;
        }
        if (avgMoves >= 5.0) {
            score += Math.min(4.0, Math.log1p(avgMoves) * 1.1);
        }
        if (hasVariantModifier(doc.key())) {
            score -= 1.8;
        }
        return score;
    }

    private static boolean hasVariantModifier(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String spaced = CAMEL_BOUNDARY.matcher(key).replaceAll("$1 $2").toLowerCase(Locale.ROOT);
        Matcher m = ALPHA_TOKENS.matcher(spaced);
        while (m.find()) {
            if (VARIANT_MODIFIERS.contains(m.group())) {
                return true;
            }
        }
        return false;
    }
}
