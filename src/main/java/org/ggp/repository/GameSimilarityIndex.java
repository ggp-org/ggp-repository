package org.ggp.repository;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
 * In-memory GDL-aware similarity index combining arity-aware rule predicates,
 * move structure, role count, structural mechanics, and lightweight text signals,
 * reranked with Maximal Marginal Relevance (MMR) and family deduplication so
 * recommendations feel genuinely related and diverse rather than duplicate clones.
 */
public final class GameSimilarityIndex {
    private static final Logger LOG = LoggerFactory.getLogger(GameSimilarityIndex.class);

    private static final Set<String> GDL_KEYWORDS = Set.of(
        "role", "init", "true", "does", "next", "legal", "goal", "terminal",
        "base", "input", "distinct", "not", "or", "and", "<=", "noop"
    );

    private static final Set<String> GRID_RELATIONS = Set.of(
        "cell", "board", "square", "loc", "location", "at", "piece", "tile", "mark"
    );

    private static final Set<String> CONTROL_RELATIONS = Set.of("control", "turn");
    private static final Set<String> STEP_RELATIONS = Set.of("step", "round", "clock", "ply");

    private static final Set<String> GENERIC_MODIFIERS = Set.of(
        "large", "small", "mini", "micro", "big", "tiny", "serial", "parallel",
        "suicide", "zerosum", "zero", "sum", "player", "players", "noops", "noop",
        "cylinder", "torus", "fixed", "alt", "variant", "simple", "hard", "easy",
        "medium", "classic", "new", "old", "single", "double", "triple", "multi",
        "coop", "freeforall", "comp", "team", "solo", "board", "pie", "walls",
        "holes", "line", "grid", "three", "four", "five", "nine", "eight", "game", "games"
    );

    private static final Set<String> TEXT_STOPWORDS = Set.of(
        "game", "player", "players", "turn", "move", "moves", "play", "board",
        "the", "and", "for", "with", "that", "this", "from", "are", "you", "your",
        "can", "has", "have", "one", "two", "each", "first"
    );

    private static final Pattern LINE_COMMENT = Pattern.compile(";[^\\r\\n]*");
    private static final Pattern TOKEN_PATTERN = Pattern.compile("\\(|\\)|[^\\s()]+");
    private static final Pattern CAMEL_BOUNDARY = Pattern.compile("([a-z])([A-Z])");
    private static final Pattern ALPHA_WORDS_3 = Pattern.compile("[a-z]{3,}");
    private static final Pattern ALPHA_WORDS_2 = Pattern.compile("[a-z]{2,}");
    private static final Pattern NON_ALPHA = Pattern.compile("[^a-z]");
    private static final Pattern DIGITS_ONLY = Pattern.compile("\\d+");

    private static final int MAX_RULESHEET_CHARS = 250_000;
    private static final int CANDIDATE_POOL_SIZE = 80;

    private final BaseGameStore baseStore;
    private final DatastoreGameStore dresdenStore;
    private final DatastoreGameStore stanfordStore;
    private final AtomicBoolean warming = new AtomicBoolean(false);
    private volatile BuiltIndex cachedIndex;

    public record SimilarGame(
        String repo,
        String key,
        String gameName,
        int version,
        int numRoles,
        boolean hasStylesheet,
        boolean hasHumanUi,
        int score,
        List<String> reasons
    ) {}

    private record RawFeatures(
        GameDocument doc,
        int numRoles,
        String alnumKey,
        String coreKey,
        String coreName,
        Set<String> ngrams,
        Map<String, Integer> predCounts,
        Map<String, Integer> moveCounts,
        Map<String, Integer> textCounts,
        double[] struct,
        boolean turnTaking,
        boolean hasGrid2d,
        boolean zeroSum
    ) {}

    private record GameProfile(
        GameDocument doc,
        int numRoles,
        String alnumKey,
        String coreKey,
        String coreName,
        Set<String> ngrams,
        Map<String, Double> predVec,
        Map<String, Double> moveVec,
        Map<String, Double> textVec,
        double[] struct,
        boolean turnTaking,
        boolean hasGrid2d,
        boolean zeroSum
    ) {}

    private record PairSim(
        double raw,
        double predSim,
        double moveSim,
        double roleSim,
        double structSim,
        double textSim
    ) {}

    private record BuiltIndex(
        Instant dresdenLoadedAt,
        Instant stanfordLoadedAt,
        List<GameProfile> allProfiles,
        Map<String, GameProfile> byExactId,
        Map<String, GameProfile> byLowerId
    ) {}

    public GameSimilarityIndex(
        BaseGameStore baseStore,
        DatastoreGameStore dresdenStore,
        DatastoreGameStore stanfordStore
    ) {
        this.baseStore = baseStore;
        this.dresdenStore = dresdenStore;
        this.stanfordStore = stanfordStore;
    }

    public void warmAsync() {
        if (!warming.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                getOrBuildIndex();
            } catch (Exception e) {
                LOG.warn("Similarity index warmup failed: {}", e.getMessage());
            } finally {
                warming.set(false);
            }
        }, "ggp-similarity-warmup");
        t.setDaemon(true);
        t.start();
    }

    public Optional<List<SimilarGame>> findSimilar(String repo, String gameKey, int requestedLimit) {
        if (repo == null || gameKey == null || repo.isBlank() || gameKey.isBlank()) {
            return Optional.empty();
        }
        int limit = Math.max(1, Math.min(12, requestedLimit));
        String normRepo = repo.toLowerCase(Locale.ROOT);
        BuiltIndex index = getOrBuildIndex();

        GameProfile query = index.byExactId().get(normRepo + ":" + gameKey);
        if (query == null) {
            query = index.byLowerId().get(normRepo + ":" + gameKey.toLowerCase(Locale.ROOT));
        }
        if (query == null) {
            return Optional.empty();
        }

        record ScoredCandidate(GameProfile profile, PairSim sim, double adjustedScore) {}

        List<ScoredCandidate> candidates = new ArrayList<>();
        for (GameProfile cand : index.allProfiles()) {
            if (cand == query) {
                continue;
            }
            if (cand.alnumKey().equals(query.alnumKey())) {
                continue;
            }
            PairSim sim = computePairSimilarity(query, cand);
            if (isSameFamily(query, cand) && sim.predSim() > 0.88 && sim.moveSim() > 0.88) {
                continue;
            }
            double bonus =
                (cand.doc().hasStylesheet() ? 0.04 : 0.0)
                    + (cand.doc().hasHumanUi() ? 0.03 : 0.0)
                    + ("base".equals(cand.doc().repo()) ? 0.03 : 0.0);
            candidates.add(new ScoredCandidate(cand, sim, sim.raw() + bonus));
        }

        candidates.sort(Comparator.comparingDouble(ScoredCandidate::adjustedScore).reversed());
        List<ScoredCandidate> pool = new ArrayList<>(
            candidates.subList(0, Math.min(CANDIDATE_POOL_SIZE, candidates.size()))
        );

        List<ScoredCandidate> selected = new ArrayList<>(limit);
        int sameAsQueryCount = 0;

        while (selected.size() < limit && !pool.isEmpty()) {
            ScoredCandidate best = null;
            double bestMmr = Double.NEGATIVE_INFINITY;

            for (ScoredCandidate cand : pool) {
                boolean matchesQueryFamily = isSameFamily(query, cand.profile());
                if (matchesQueryFamily && sameAsQueryCount >= 1) {
                    continue;
                }
                boolean conflictsWithSelected = false;
                double maxRedundancy = 0.0;
                for (ScoredCandidate chosen : selected) {
                    if (isSameFamily(cand.profile(), chosen.profile())) {
                        conflictsWithSelected = true;
                        break;
                    }
                    PairSim between = computePairSimilarity(cand.profile(), chosen.profile());
                    if (between.predSim() > 0.85 && between.moveSim() > 0.85) {
                        conflictsWithSelected = true;
                        break;
                    }
                    if (between.raw() > maxRedundancy) {
                        maxRedundancy = between.raw();
                    }
                }
                if (conflictsWithSelected) {
                    continue;
                }
                double mmr = 0.64 * cand.adjustedScore() - 0.36 * maxRedundancy;
                if (mmr > bestMmr) {
                    bestMmr = mmr;
                    best = cand;
                }
            }

            if (best == null) {
                break;
            }
            selected.add(best);
            if (isSameFamily(query, best.profile())) {
                sameAsQueryCount++;
            }
            final ScoredCandidate picked = best;
            pool.removeIf(item -> item == picked);
        }

        List<SimilarGame> results = new ArrayList<>(selected.size());
        for (ScoredCandidate sc : selected) {
            GameDocument d = sc.profile().doc();
            int pct = (int) Math.round(Math.max(1.0, Math.min(99.0, sc.sim().raw() * 100.0)));
            results.add(new SimilarGame(
                d.repo(),
                d.key(),
                d.gameName(),
                d.version(),
                sc.profile().numRoles(),
                d.hasStylesheet(),
                d.hasHumanUi(),
                pct,
                buildReasons(query, sc.profile(), sc.sim())
            ));
        }
        return Optional.of(List.copyOf(results));
    }

    private BuiltIndex getOrBuildIndex() {
        Instant dresdenAt = dresdenStore != null ? dresdenStore.snapshotLoadedAt() : Instant.EPOCH;
        Instant stanfordAt = stanfordStore != null ? stanfordStore.snapshotLoadedAt() : Instant.EPOCH;
        BuiltIndex current = cachedIndex;
        if (current != null
            && current.dresdenLoadedAt().equals(dresdenAt)
            && current.stanfordLoadedAt().equals(stanfordAt)) {
            return current;
        }
        synchronized (this) {
            dresdenAt = dresdenStore != null ? dresdenStore.snapshotLoadedAt() : Instant.EPOCH;
            stanfordAt = stanfordStore != null ? stanfordStore.snapshotLoadedAt() : Instant.EPOCH;
            current = cachedIndex;
            if (current != null
                && current.dresdenLoadedAt().equals(dresdenAt)
                && current.stanfordLoadedAt().equals(stanfordAt)) {
                return current;
            }
            long startMs = System.currentTimeMillis();
            List<GameDocument> docs = new ArrayList<>();
            if (baseStore != null) {
                docs.addAll(baseStore.getGameDocuments());
            }
            if (dresdenStore != null) {
                docs.addAll(dresdenStore.getGameDocuments("dresden"));
            }
            if (stanfordStore != null) {
                docs.addAll(stanfordStore.getGameDocuments("stanford"));
            }
            BuiltIndex rebuilt = buildIndex(docs, dresdenAt, stanfordAt);
            cachedIndex = rebuilt;
            LOG.info(
                "Built similarity index for {} games in {} ms",
                rebuilt.allProfiles().size(),
                System.currentTimeMillis() - startMs
            );
            return rebuilt;
        }
    }

    private static BuiltIndex buildIndex(List<GameDocument> docs, Instant dresdenAt, Instant stanfordAt) {
        List<RawFeatures> raws = new ArrayList<>(docs.size());
        for (GameDocument doc : docs) {
            raws.add(extractFeatures(doc));
        }
        int n = Math.max(1, raws.size());
        Map<String, Double> idfPreds = buildIdf(raws, RawFeatures::predCounts, n);
        Map<String, Double> idfMoves = buildIdf(raws, RawFeatures::moveCounts, n);
        Map<String, Double> idfText = buildIdf(raws, RawFeatures::textCounts, n);

        List<GameProfile> profiles = new ArrayList<>(raws.size());
        Map<String, GameProfile> byExact = new HashMap<>(raws.size() * 2);
        Map<String, GameProfile> byLower = new HashMap<>(raws.size() * 2);

        for (RawFeatures raw : raws) {
            GameProfile p = new GameProfile(
                raw.doc(),
                raw.numRoles(),
                raw.alnumKey(),
                raw.coreKey(),
                raw.coreName(),
                raw.ngrams(),
                tfidfVector(raw.predCounts(), idfPreds),
                tfidfVector(raw.moveCounts(), idfMoves),
                tfidfVector(raw.textCounts(), idfText),
                raw.struct(),
                raw.turnTaking(),
                raw.hasGrid2d(),
                raw.zeroSum()
            );
            profiles.add(p);
            String repo = raw.doc().repo().toLowerCase(Locale.ROOT);
            byExact.putIfAbsent(repo + ":" + raw.doc().key(), p);
            byLower.putIfAbsent(repo + ":" + raw.doc().key().toLowerCase(Locale.ROOT), p);
        }

        return new BuiltIndex(
            dresdenAt,
            stanfordAt,
            List.copyOf(profiles),
            Collections.unmodifiableMap(byExact),
            Collections.unmodifiableMap(byLower)
        );
    }

    private static RawFeatures extractFeatures(GameDocument doc) {
        String kif = doc.rulesheet() == null ? "" : doc.rulesheet();
        if (kif.length() > MAX_RULESHEET_CHARS) {
            kif = kif.substring(0, MAX_RULESHEET_CHARS);
        }
        String withoutComments = LINE_COMMENT.matcher(kif).replaceAll("").toLowerCase(Locale.ROOT);
        List<Object> topLevel = parseSexp(withoutComments);

        Map<String, Integer> predCounts = new HashMap<>();
        Map<String, Integer> moveCounts = new HashMap<>();
        Set<String> roleSet = new HashSet<>();
        Set<Integer> goalVals = new HashSet<>();

        int ruleCount = topLevel.size();
        int initCount = 0;
        int derivedCount = 0;
        boolean[] flags = new boolean[4]; // [0]=hasNoop, [1]=hasControl, [2]=hasStep, [3]=hasGrid2d
        int[] maxMoveArity = new int[1];

        for (Object expr : topLevel) {
            if (expr instanceof List<?> list && !list.isEmpty()) {
                Object first = list.get(0);
                if (first instanceof String head) {
                    if ("role".equals(head) && list.size() == 2 && list.get(1) instanceof String r && !r.startsWith("?")) {
                        roleSet.add(r);
                        continue;
                    }
                    if ("<=".equals(head)) {
                        derivedCount++;
                    } else if ("init".equals(head)) {
                        initCount++;
                    }
                }
            }
            walkExpr(expr, predCounts, moveCounts, goalVals, flags, maxMoveArity);
        }

        int numRoles = !roleSet.isEmpty()
            ? roleSet.size()
            : (doc.numRoles() > 0 ? doc.numRoles() : doc.roleNames().size());

        boolean turnTaking = flags[0] || flags[1];
        boolean hasStep = flags[2];
        boolean hasGrid2d = flags[3];
        boolean zeroSum = goalVals.contains(0) && goalVals.contains(100) && goalVals.size() <= 4;

        double[] struct = new double[] {
            Math.log1p(ruleCount) / 7.0,
            Math.log1p(initCount) / 6.0,
            Math.log1p(predCounts.size()) / 5.0,
            turnTaking ? 1.0 : 0.0,
            hasStep ? 1.0 : 0.0,
            hasGrid2d ? 1.0 : 0.0,
            Math.min(1.0, maxMoveArity[0] / 5.0),
            (double) derivedCount / Math.max(1, ruleCount),
            zeroSum ? 1.0 : 0.0
        };

        Map<String, Integer> textCounts = new HashMap<>();
        String combinedText = (doc.gameName() == null ? "" : doc.gameName()) + " " + doc.key() + " "
            + (doc.description() == null ? "" : doc.description());
        String splitText = CAMEL_BOUNDARY.matcher(combinedText).replaceAll("$1 $2").toLowerCase(Locale.ROOT);
        Matcher wm = ALPHA_WORDS_3.matcher(splitText);
        while (wm.find()) {
            String tok = wm.group();
            if (!TEXT_STOPWORDS.contains(tok)) {
                textCounts.merge(tok, 1, Integer::sum);
            }
        }

        String alnumKey = NON_ALPHA.matcher(doc.key().toLowerCase(Locale.ROOT)).replaceAll("");
        String coreKey = buildCoreStem(doc.key(), alnumKey);
        String nameAlnum = doc.gameName() == null ? "" : NON_ALPHA.matcher(doc.gameName().toLowerCase(Locale.ROOT)).replaceAll("");
        String coreName = buildCoreStem(doc.gameName() == null ? "" : doc.gameName(), nameAlnum);

        Set<String> ngrams = new HashSet<>();
        addCharNgrams(coreKey, 4, ngrams);
        addCharNgrams(coreName, 4, ngrams);

        return new RawFeatures(
            doc,
            numRoles,
            alnumKey,
            coreKey,
            coreName,
            Set.copyOf(ngrams),
            predCounts,
            moveCounts,
            textCounts,
            struct,
            turnTaking,
            hasGrid2d,
            zeroSum
        );
    }

    private static void walkExpr(
        Object node,
        Map<String, Integer> predCounts,
        Map<String, Integer> moveCounts,
        Set<Integer> goalVals,
        boolean[] flags,
        int[] maxMoveArity
    ) {
        if (!(node instanceof List<?> list) || list.isEmpty()) {
            return;
        }
        Object headObj = list.get(0);
        if (!(headObj instanceof String head)) {
            return;
        }
        if ("<=".equals(head)) {
            for (int i = 1; i < list.size(); i++) {
                walkExpr(list.get(i), predCounts, moveCounts, goalVals, flags, maxMoveArity);
            }
            return;
        }
        if ("goal".equals(head) && list.size() >= 3 && list.get(2) instanceof String g && DIGITS_ONLY.matcher(g).matches()) {
            try {
                goalVals.add(Integer.parseInt(g));
            } catch (NumberFormatException ignored) {
                // ignore huge literals
            }
            return;
        }
        if (("legal".equals(head) || "does".equals(head)) && list.size() >= 3) {
            Object mv = list.get(2);
            if (mv instanceof String mvAtom) {
                if ("noop".equals(mvAtom)) {
                    flags[0] = true;
                } else if (!mvAtom.startsWith("?")) {
                    moveCounts.merge(mvAtom + "/0", 1, Integer::sum);
                }
            } else if (mv instanceof List<?> mvList && !mvList.isEmpty() && mvList.get(0) instanceof String fn && !fn.startsWith("?")) {
                int arity = mvList.size() - 1;
                if (arity > maxMoveArity[0]) {
                    maxMoveArity[0] = arity;
                }
                moveCounts.merge(fn + "/" + arity, 1, Integer::sum);
                moveCounts.merge("arity:" + arity, 1, Integer::sum);
            }
            return;
        }
        if (("init".equals(head) || "true".equals(head) || "next".equals(head)) && list.size() >= 2) {
            Object fact = list.get(1);
            if (fact instanceof List<?> factList && !factList.isEmpty() && factList.get(0) instanceof String rel) {
                int arity = factList.size() - 1;
                if (!rel.startsWith("?") && !GDL_KEYWORDS.contains(rel)) {
                    predCounts.merge(rel + "/" + arity, 1, Integer::sum);
                    if (CONTROL_RELATIONS.contains(rel)) {
                        flags[1] = true;
                    }
                    if (STEP_RELATIONS.contains(rel)) {
                        flags[2] = true;
                    }
                    if (arity >= 3 && GRID_RELATIONS.contains(rel)) {
                        flags[3] = true;
                    }
                }
            } else if (fact instanceof String factAtom && !factAtom.startsWith("?") && !GDL_KEYWORDS.contains(factAtom)) {
                predCounts.merge(factAtom + "/0", 1, Integer::sum);
            }
            return;
        }
        if ("not".equals(head) || "or".equals(head) || "distinct".equals(head)) {
            for (int i = 1; i < list.size(); i++) {
                walkExpr(list.get(i), predCounts, moveCounts, goalVals, flags, maxMoveArity);
            }
            return;
        }
        if (!head.startsWith("?") && !GDL_KEYWORDS.contains(head) && !DIGITS_ONLY.matcher(head).matches()) {
            predCounts.merge(head + "/" + (list.size() - 1), 1, Integer::sum);
        }
    }

    private static List<Object> parseSexp(String lowerNoComments) {
        Deque<List<Object>> stack = new ArrayDeque<>();
        stack.push(new ArrayList<>());
        Matcher m = TOKEN_PATTERN.matcher(lowerNoComments);
        while (m.find()) {
            String tok = m.group();
            if ("(".equals(tok)) {
                List<Object> next = new ArrayList<>();
                stack.peek().add(next);
                stack.push(next);
            } else if (")".equals(tok)) {
                if (stack.size() > 1) {
                    stack.pop();
                }
            } else {
                stack.peek().add(tok);
            }
        }
        return stack.peekLast();
    }

    static String computeFamilyStem(String key, String gameName) {
        String safeKey = key == null ? "" : key;
        String fallback = NON_ALPHA.matcher(safeKey.toLowerCase(Locale.ROOT)).replaceAll("");
        String stem = buildCoreStem(safeKey, fallback);
        if (stem.isEmpty() && gameName != null && !gameName.isBlank()) {
            String nameFallback = NON_ALPHA.matcher(gameName.toLowerCase(Locale.ROOT)).replaceAll("");
            return buildCoreStem(gameName, nameFallback);
        }
        return stem;
    }

    private static String buildCoreStem(String raw, String fallbackAlnum) {
        if (raw == null || raw.isBlank()) {
            return fallbackAlnum;
        }
        String spaced = CAMEL_BOUNDARY.matcher(raw).replaceAll("$1 $2").toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        Matcher m = ALPHA_WORDS_2.matcher(spaced);
        while (m.find()) {
            String w = m.group();
            if (!GENERIC_MODIFIERS.contains(w)) {
                sb.append(w);
            }
        }
        return sb.length() > 0 ? sb.toString() : fallbackAlnum;
    }

    private static void addCharNgrams(String s, int n, Set<String> out) {
        if (s == null || s.isEmpty()) {
            return;
        }
        if (s.length() < n) {
            out.add(s);
            return;
        }
        for (int i = 0; i <= s.length() - n; i++) {
            out.add(s.substring(i, i + n));
        }
    }

    @FunctionalInterface
    private interface CountsExtractor {
        Map<String, Integer> get(RawFeatures raw);
    }

    private static Map<String, Double> buildIdf(List<RawFeatures> raws, CountsExtractor extractor, int docCount) {
        Map<String, Integer> df = new HashMap<>();
        for (RawFeatures r : raws) {
            for (String tok : extractor.get(r).keySet()) {
                df.merge(tok, 1, Integer::sum);
            }
        }
        Map<String, Double> idf = new HashMap<>(df.size() * 2);
        for (Map.Entry<String, Integer> e : df.entrySet()) {
            idf.put(e.getKey(), Math.log((docCount + 1.0) / (e.getValue() + 1.0)) + 1.0);
        }
        return idf;
    }

    private static Map<String, Double> tfidfVector(Map<String, Integer> counts, Map<String, Double> idf) {
        if (counts.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> vec = new HashMap<>(counts.size() * 2);
        double normSq = 0.0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            double weight = Math.log1p(e.getValue()) * idf.getOrDefault(e.getKey(), 1.0);
            vec.put(e.getKey(), weight);
            normSq += weight * weight;
        }
        double norm = Math.sqrt(normSq);
        if (norm <= 0.0) {
            return Map.of();
        }
        for (Map.Entry<String, Double> e : vec.entrySet()) {
            e.setValue(e.getValue() / norm);
        }
        return vec;
    }

    private static double dot(Map<String, Double> a, Map<String, Double> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        Map<String, Double> small = a.size() <= b.size() ? a : b;
        Map<String, Double> large = small == a ? b : a;
        double sum = 0.0;
        for (Map.Entry<String, Double> e : small.entrySet()) {
            Double other = large.get(e.getKey());
            if (other != null) {
                sum += e.getValue() * other;
            }
        }
        return sum;
    }

    private static double structSimilarity(double[] a, double[] b) {
        double sq = 0.0;
        for (int i = 0; i < a.length; i++) {
            double d = a[i] - b[i];
            sq += d * d;
        }
        return Math.exp(-0.9 * Math.sqrt(sq));
    }

    private static PairSim computePairSimilarity(GameProfile a, GameProfile b) {
        double roleSim;
        if (a.numRoles() == b.numRoles() && a.numRoles() > 0) {
            roleSim = 1.0;
        } else if (Math.abs(a.numRoles() - b.numRoles()) == 1 && Math.min(a.numRoles(), b.numRoles()) >= 2) {
            roleSim = 0.45;
        } else {
            roleSim = 0.0;
        }
        double predSim = dot(a.predVec(), b.predVec());
        double moveSim = dot(a.moveVec(), b.moveVec());
        double structSim = structSimilarity(a.struct(), b.struct());
        double textSim = dot(a.textVec(), b.textVec());
        double raw = 0.34 * predSim + 0.15 * moveSim + 0.25 * roleSim + 0.17 * structSim + 0.09 * textSim;
        if ((a.numRoles() == 1) != (b.numRoles() == 1)) {
            raw *= 0.70;
        }
        return new PairSim(raw, predSim, moveSim, roleSim, structSim, textSim);
    }

    private static boolean isSameFamily(GameProfile a, GameProfile b) {
        if (a.alnumKey().equals(b.alnumKey()) || a.coreKey().equals(b.coreKey())) {
            return true;
        }
        if (!a.coreName().isEmpty() && a.coreName().equals(b.coreName())) {
            return true;
        }
        if (containsStem(a.coreKey(), b.coreKey()) || containsStem(a.coreName(), b.coreName())) {
            return true;
        }
        Set<String> na = a.ngrams();
        Set<String> nb = b.ngrams();
        if (!na.isEmpty() && !nb.isEmpty()) {
            int minLen = Math.min(na.size(), nb.size());
            if (minLen >= 3) {
                int inter = 0;
                Set<String> small = na.size() <= nb.size() ? na : nb;
                Set<String> large = small == na ? nb : na;
                for (String g : small) {
                    if (large.contains(g)) {
                        inter++;
                    }
                }
                if (((double) inter / minLen) >= 0.45) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsStem(String a, String b) {
        return a.length() >= 5 && b.length() >= 5 && (a.contains(b) || b.contains(a));
    }

    private static List<String> buildReasons(GameProfile q, GameProfile c, PairSim sim) {
        List<String> reasons = new ArrayList<>(3);
        if (sim.predSim() >= 0.25 && sim.moveSim() >= 0.40) {
            reasons.add("Shared GDL rules & moves");
        } else if (sim.predSim() >= 0.20) {
            reasons.add("Shared rule mechanics");
        } else if (sim.moveSim() >= 0.45) {
            reasons.add("Similar move structure");
        }

        if (q.hasGrid2d() && c.hasGrid2d() && q.turnTaking() && c.turnTaking()) {
            reasons.add("Turn-based grid");
        } else if (!q.turnTaking() && !c.turnTaking() && q.numRoles() >= 2 && c.numRoles() >= 2) {
            reasons.add("Simultaneous play");
        } else if (sim.structSim() >= 0.72) {
            reasons.add("Similar rule complexity");
        }

        if (q.zeroSum() && c.zeroSum() && q.numRoles() == 2 && c.numRoles() == 2) {
            reasons.add("Zero-sum");
        }

        if (reasons.size() < 2 && q.numRoles() == c.numRoles() && q.numRoles() > 0) {
            reasons.add(q.numRoles() == 1 ? "1-player puzzle" : q.numRoles() + "-player");
        }

        return reasons.size() > 3 ? List.copyOf(reasons.subList(0, 3)) : List.copyOf(reasons);
    }
}
