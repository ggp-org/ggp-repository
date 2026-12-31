package org.ggp.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Serves the static {@code /base/} game repository from disk with:
 * - strict canonical path containment (preventing path traversal),
 * - exact binary reads (fixing the legacy 1024-byte buffer padding bug),
 * - HTTPS {@code &ROOT;} entity rewriting for XSLT stylesheets,
 * - safe {@code [BOARD_INTERFACE_JS]} substitution using {@link Matcher#quoteReplacement}.
 */
public final class BaseGameStore {
    private static final Logger LOG = LoggerFactory.getLogger(BaseGameStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern VERSION_DIR = Pattern.compile("^v(\\d+)$");
    private static final Pattern VERSIONED_PATH = Pattern.compile("^(/games/[^/]+)/v(\\d+)/([^/]+)$");
    private static final Pattern UNVERSIONED_PATH = Pattern.compile("^(/games/[^/]+)/([^/]+)$");

    private final Path rootDir;
    private final Path gamesDir;
    private final String repoBaseUrl;
    private final ConcurrentHashMap<String, byte[]> smallCache = new ConcurrentHashMap<>();
    private volatile byte[] cachedMetadataMap;
    private volatile byte[] cachedGameList;
    private volatile List<GameDocument> cachedDocuments;

    public BaseGameStore(Path rootDir, String repoBaseUrl) {
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.gamesDir = this.rootDir.resolve("games").normalize();
        this.repoBaseUrl = repoBaseUrl.replaceAll("/+$", "");
    }

    public record ResourceResponse(byte[] bytes, String contentType) {}

    public Optional<ResourceResponse> get(String subPath) throws IOException {
        return get(subPath, null);
    }

    public Optional<ResourceResponse> get(String subPath, String requestScheme) throws IOException {
        if (subPath == null || subPath.isBlank()) {
            return Optional.empty();
        }
        String normalizedPath = normalizeSubPath(subPath);
        if (normalizedPath == null) {
            return Optional.empty();
        }

        if (normalizedPath.equals("/games/") || normalizedPath.equals("/games")) {
            return Optional.of(new ResourceResponse(getGameListJson(), "application/json; charset=utf-8"));
        }
        if (normalizedPath.equals("/games/metadata")) {
            return Optional.of(new ResourceResponse(getAllMetadataJson(), "application/json; charset=utf-8"));
        }

        if (!normalizedPath.startsWith("/games/")) {
            if (!normalizedPath.startsWith("/resources/")) {
                return Optional.empty();
            }
            return readDirectResource(normalizedPath, requestScheme);
        }

        // Accessing a game folder returns its METADATA JSON
        if (normalizedPath.endsWith("/")) {
            normalizedPath = normalizedPath + "METADATA";
        }

        String prefix;
        String suffix;
        Integer explicitVersion = null;
        Matcher vMatcher = VERSIONED_PATH.matcher(normalizedPath);
        if (vMatcher.matches()) {
            prefix = vMatcher.group(1);
            try {
                explicitVersion = Integer.parseInt(vMatcher.group(2));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
            suffix = vMatcher.group(3);
        } else {
            Matcher uMatcher = UNVERSIONED_PATH.matcher(normalizedPath);
            if (!uMatcher.matches()) {
                return Optional.empty();
            }
            prefix = uMatcher.group(1);
            suffix = uMatcher.group(2);
        }

        if (!isSafeSingleSegment(suffix)) {
            return Optional.empty();
        }

        Path gameDir = resolveSafe(prefix.substring(1));
        if (gameDir == null || !Files.isDirectory(gameDir)) {
            return Optional.empty();
        }
        int maxVersion = findMaxVersion(gameDir);
        int targetVersion = explicitVersion != null ? explicitVersion : maxVersion;
        if (targetVersion < 0 || targetVersion > maxVersion) {
            return Optional.empty();
        }

        for (int v = targetVersion; v >= 0; v--) {
            Path candidate = resolveVersionedFile(gameDir, v, suffix);
            if (candidate != null && Files.isRegularFile(candidate)) {
                if ("METADATA".equals(suffix)) {
                    byte[] enriched = buildEnrichedMetadata(prefix, candidate, explicitVersion, maxVersion);
                    return Optional.of(new ResourceResponse(enriched, "application/json; charset=utf-8"));
                }
                return Optional.of(readTransformedFile(candidate, requestScheme));
            }
        }
        return Optional.empty();
    }

    public Optional<ResourceResponse> readRobotsTxt() throws IOException {
        Path robots = resolveSafe("robots.txt");
        if (robots == null || !Files.isRegularFile(robots)) {
            return Optional.empty();
        }
        return Optional.of(new ResourceResponse(Files.readAllBytes(robots), "text/plain; charset=utf-8"));
    }

    private Optional<ResourceResponse> readDirectResource(String normalizedPath, String requestScheme) throws IOException {
        Path target = resolveSafe(normalizedPath.substring(1));
        if (target == null || !Files.exists(target)) {
            return Optional.empty();
        }
        if (Files.isDirectory(target)) {
            List<String> names = new ArrayList<>();
            try (Stream<Path> stream = Files.list(target)) {
                stream.map(p -> normalizeEntryName(p.getFileName().toString())).forEach(names::add);
            }
            Collections.sort(names);
            return Optional.of(new ResourceResponse(MAPPER.writeValueAsBytes(names), "application/json; charset=utf-8"));
        }
        return Optional.of(readTransformedFile(target, requestScheme));
    }

    private String effectiveRepoBaseUrl(String requestScheme) {
        if ("http".equalsIgnoreCase(requestScheme) && repoBaseUrl.startsWith("https://")) {
            return "http://" + repoBaseUrl.substring("https://".length());
        }
        if ("https".equalsIgnoreCase(requestScheme) && repoBaseUrl.startsWith("http://")) {
            return "https://" + repoBaseUrl.substring("http://".length());
        }
        return repoBaseUrl;
    }

    private volatile String cachedBoardInterfaceJs;
    private volatile long cachedBoardInterfaceMtime = Long.MIN_VALUE;

    private String readBoardInterfaceJs() throws IOException {
        Path boardJs = resolveSafe("resources/scripts/BoardInterface.js");
        if (boardJs == null || !Files.isRegularFile(boardJs)) {
            return null;
        }
        long mtime = -1L;
        try {
            mtime = Files.getLastModifiedTime(boardJs).toMillis();
        } catch (IOException ignored) {
            mtime = -1L;
        }
        String cached = cachedBoardInterfaceJs;
        if (cached != null && mtime == cachedBoardInterfaceMtime) {
            return cached;
        }
        String loaded = Files.readString(boardJs, StandardCharsets.UTF_8);
        cachedBoardInterfaceJs = loaded;
        cachedBoardInterfaceMtime = mtime;
        return loaded;
    }

    private ResourceResponse readTransformedFile(Path file, String requestScheme) throws IOException {
        String name = file.getFileName().toString().toLowerCase();
        if (name.endsWith(".xsl")) {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            String transformed = "<!DOCTYPE stylesheet [<!ENTITY ROOT \"" + effectiveRepoBaseUrl(requestScheme) + "\">]>\n\n" + content;
            return new ResourceResponse(transformed.getBytes(StandardCharsets.UTF_8), "application/xml; charset=utf-8");
        }
        if (name.endsWith(".js")) {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            if (content.contains("[BOARD_INTERFACE_JS]")) {
                String commonJs = readBoardInterfaceJs();
                if (commonJs != null) {
                    content = content.replaceFirst(
                        Pattern.quote("[BOARD_INTERFACE_JS]"),
                        Matcher.quoteReplacement(commonJs)
                    );
                }
            }
            return new ResourceResponse(content.getBytes(StandardCharsets.UTF_8), "application/javascript; charset=utf-8");
        }
        return new ResourceResponse(Files.readAllBytes(file), contentTypeFor(name));
    }

    private byte[] buildEnrichedMetadata(
        String prefix,
        Path metadataFile,
        Integer explicitVersion,
        int maxVersion
    ) throws IOException {
        String cacheKey = prefix + "|v=" + (explicitVersion == null ? "latest" : explicitVersion) + "|" + metadataFile;
        byte[] cached = smallCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        String rawMeta = Files.readString(metadataFile, StandardCharsets.UTF_8);
        ObjectNode node = (ObjectNode) MAPPER.readTree(rawMeta);
        node.put("version", explicitVersion != null ? explicitVersion : maxVersion);

        if (node.hasNonNull("rulesheet")) {
            String rulesheetName = node.get("rulesheet").asText();
            if (isSafeSingleSegment(rulesheetName)) {
                int rulesVersion = explicitVersion != null ? explicitVersion : maxVersion;
                Path gameDir = resolveSafe(prefix.substring(1));
                if (gameDir != null) {
                    for (int v = rulesVersion; v >= 0; v--) {
                        Path ruleFile = resolveVersionedFile(gameDir, v, rulesheetName);
                        if (ruleFile != null && Files.isRegularFile(ruleFile)) {
                            String rulesheet = Files.readString(ruleFile, StandardCharsets.UTF_8);
                            try {
                                MetadataCompleter.completeFromRulesheet(node, rulesheet);
                            } catch (RuntimeException e) {
                                LOG.warn("Failed computing roles for {}: {}", prefix, e.getMessage());
                            }
                            break;
                        }
                    }
                }
            }
        }

        byte[] result = MAPPER.writeValueAsBytes(node);
        smallCache.put(cacheKey, result);
        return result;
    }

    private byte[] getGameListJson() throws IOException {
        byte[] existing = cachedGameList;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedGameList != null) {
                return cachedGameList;
            }
            List<String> keys = listGameKeys();
            cachedGameList = MAPPER.writeValueAsBytes(keys);
            return cachedGameList;
        }
    }

    private byte[] getAllMetadataJson() throws IOException {
        byte[] existing = cachedMetadataMap;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedMetadataMap != null) {
                return cachedMetadataMap;
            }
            ObjectNode mapNode = MAPPER.createObjectNode();
            for (String key : listGameKeys()) {
                try {
                    Optional<ResourceResponse> meta = get("/games/" + key + "/");
                    if (meta.isPresent()) {
                        mapNode.set(key, MAPPER.readTree(meta.get().bytes()));
                    }
                } catch (Exception e) {
                    LOG.warn("Skipping metadata for base game {}: {}", key, e.getMessage());
                }
            }
            cachedMetadataMap = MAPPER.writeValueAsBytes(mapNode);
            return cachedMetadataMap;
        }
    }

    public List<GameDocument> getGameDocuments() {
        List<GameDocument> existing = cachedDocuments;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedDocuments != null) {
                return cachedDocuments;
            }
            List<GameDocument> docs = new ArrayList<>();
            try {
                for (String key : listGameKeys()) {
                    try {
                        Optional<ResourceResponse> metaResp = get("/games/" + key + "/");
                        if (metaResp.isEmpty()) {
                            continue;
                        }
                        JsonNode meta = MAPPER.readTree(metaResp.get().bytes());
                        String gameName = meta.path("gameName").asText("");
                        if (gameName.isBlank()) {
                            gameName = key;
                        }
                        int version = meta.path("version").asInt(0);
                        int numRoles = meta.path("numRoles").asInt(0);
                        List<String> roleNames = new ArrayList<>();
                        JsonNode rolesNode = meta.path("roleNames");
                        if (rolesNode.isArray()) {
                            for (JsonNode r : rolesNode) {
                                String rv = r.asText("");
                                if (!rv.isBlank()) {
                                    roleNames.add(rv);
                                }
                            }
                        }
                        if (numRoles <= 0 && !roleNames.isEmpty()) {
                            numRoles = roleNames.size();
                        }
                        boolean hasStylesheet = !meta.path("stylesheet").asText("").isBlank();
                        boolean hasHumanUi = !meta.path("user_interface").asText("").isBlank();
                        String rulesheet = readLatestTextFile(key, version, meta.path("rulesheet").asText(""));
                        String description = readLatestTextFile(key, version, meta.path("description").asText(""));
                        docs.add(new GameDocument(
                            "base",
                            key,
                            gameName,
                            version,
                            numRoles,
                            List.copyOf(roleNames),
                            hasStylesheet,
                            hasHumanUi,
                            rulesheet,
                            description
                        ));
                    } catch (Exception e) {
                        LOG.warn("Skipping similarity document for base game {}: {}", key, e.getMessage());
                    }
                }
            } catch (IOException e) {
                LOG.warn("Failed listing base games for similarity index: {}", e.getMessage());
            }
            cachedDocuments = List.copyOf(docs);
            return cachedDocuments;
        }
    }

    private String readLatestTextFile(String gameKey, int version, String filename) {
        if (!isSafeSingleSegment(filename)) {
            return "";
        }
        Path gameDir = resolveSafe("games/" + gameKey);
        if (gameDir == null || !Files.isDirectory(gameDir)) {
            return "";
        }
        for (int v = version; v >= 0; v--) {
            Path candidate = resolveVersionedFile(gameDir, v, filename);
            if (candidate != null && Files.isRegularFile(candidate)) {
                try {
                    return Files.readString(candidate, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    return "";
                }
            }
        }
        return "";
    }

    private List<String> listGameKeys() throws IOException {
        if (!Files.isDirectory(gamesDir)) {
            return List.of();
        }
        List<String> keys = new ArrayList<>();
        try (Stream<Path> stream = Files.list(gamesDir)) {
            stream.filter(Files::isDirectory)
                .map(p -> normalizeEntryName(p.getFileName().toString()))
                .filter(name -> !name.isEmpty() && !name.startsWith("."))
                .forEach(keys::add);
        }
        Collections.sort(keys);
        return keys;
    }

    private int findMaxVersion(Path gameDir) throws IOException {
        int max = 0;
        try (Stream<Path> stream = Files.list(gameDir)) {
            for (Path child : (Iterable<Path>) stream::iterator) {
                if (!Files.isDirectory(child)) {
                    continue;
                }
                Matcher m = VERSION_DIR.matcher(normalizeEntryName(child.getFileName().toString()));
                if (m.matches()) {
                    max = Math.max(max, Integer.parseInt(m.group(1)));
                }
            }
        }
        return max;
    }

    private Path resolveVersionedFile(Path gameDir, int version, String filename) {
        Path base = version == 0 ? gameDir : gameDir.resolve("v" + version);
        Path candidate = base.resolve(filename).normalize();
        if (!candidate.startsWith(rootDir) || !candidate.startsWith(gamesDir)) {
            return null;
        }
        return candidate;
    }

    private Path resolveSafe(String relativePath) {
        if (relativePath.contains("\0") || relativePath.contains("\\")) {
            return null;
        }
        Path candidate = rootDir.resolve(relativePath).normalize();
        if (!candidate.startsWith(rootDir)) {
            return null;
        }
        // Explicitly prevent escaping into disabled_games
        Path disabledDir = rootDir.resolve("disabled_games").normalize();
        if (candidate.startsWith(disabledDir)) {
            return null;
        }
        return candidate;
    }

    private static String normalizeSubPath(String raw) {
        if (raw.contains("\0") || raw.contains("\\") || raw.contains("..")) {
            return null;
        }
        return raw.startsWith("/") ? raw : "/" + raw;
    }

    private static String normalizeEntryName(String name) {
        int end = name.length();
        while (end > 0 && name.charAt(end - 1) == '/') {
            end--;
        }
        return end == name.length() ? name : name.substring(0, end);
    }

    private static boolean isSafeSingleSegment(String value) {
        return value != null
            && !value.isEmpty()
            && !value.contains("/")
            && !value.contains("\\")
            && !value.contains("..")
            && !value.contains("\0");
    }

    public static String contentTypeFor(String lowerFilename) {
        if (lowerFilename.endsWith(".png")) return "image/png";
        if (lowerFilename.endsWith(".jpg") || lowerFilename.endsWith(".jpeg")) return "image/jpeg";
        if (lowerFilename.endsWith(".gif")) return "image/gif";
        if (lowerFilename.endsWith(".svg")) return "image/svg+xml";
        if (lowerFilename.endsWith(".ico")) return "image/x-icon";
        if (lowerFilename.endsWith(".css")) return "text/css; charset=utf-8";
        if (lowerFilename.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (lowerFilename.endsWith(".json") || lowerFilename.endsWith("metadata")) return "application/json; charset=utf-8";
        if (lowerFilename.endsWith(".xsl") || lowerFilename.endsWith(".xml")) return "application/xml; charset=utf-8";
        if (lowerFilename.endsWith(".html") || lowerFilename.endsWith(".htm")) return "text/html; charset=utf-8";
        if (lowerFilename.endsWith(".kif") || lowerFilename.endsWith(".txt")) return "text/plain; charset=utf-8";
        return "application/octet-stream";
    }
}
