package org.ggp.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import com.google.cloud.datastore.Query;
import com.google.cloud.datastore.QueryResults;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.ggp.cloud.datastore.DatastoreClients;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only Cloud Datastore adapter for historical mirrored games
 * ({@code CachedDresdenGame} and {@code CachedStanfordGame}) with bounded TTL
 * caching and non-blocking stale-while-revalidate background refresh.
 */
public final class DatastoreGameStore {
    private static final Logger LOG = LoggerFactory.getLogger(DatastoreGameStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration CACHE_TTL = Duration.ofMinutes(30);
    private static final Duration NEGATIVE_CACHE_TTL = Duration.ofMinutes(5);
    private static final int MAX_NEGATIVE_CACHE_SIZE = 2048;

    private final Datastore datastore;
    private final String entityKind;
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Snapshot>> inFlightLoad =
        new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> negativeCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Snapshot snapshot;

    private boolean isNegativelyCached(String gameKey) {
        Long expiresAt = negativeCache.get(gameKey);
        if (expiresAt == null) {
            return false;
        }
        if (System.currentTimeMillis() >= expiresAt) {
            negativeCache.remove(gameKey, expiresAt);
            return false;
        }
        return true;
    }

    private void recordNegativeCache(String gameKey) {
        long now = System.currentTimeMillis();
        if (negativeCache.size() >= MAX_NEGATIVE_CACHE_SIZE) {
            negativeCache.entrySet().removeIf(e -> now >= e.getValue());
            if (negativeCache.size() >= MAX_NEGATIVE_CACHE_SIZE) {
                negativeCache.clear();
            }
        }
        negativeCache.put(gameKey, now + NEGATIVE_CACHE_TTL.toMillis());
    }

    private record CachedEntry(
        String gameKey,
        String name,
        String curator,
        String rulesheet,
        String description,
        byte[] metadataBytes
    ) {}

    private record Snapshot(
        Instant loadedAt,
        Map<String, CachedEntry> byKey,
        byte[] keyListJson,
        byte[] allMetadataJson,
        List<GameDocument> documents
    ) {}

    public DatastoreGameStore(Datastore datastore, String entityKind) {
        this.datastore = datastore;
        this.entityKind = entityKind;
    }

    public Instant snapshotLoadedAt() {
        Snapshot current = snapshot;
        return current != null ? current.loadedAt() : Instant.EPOCH;
    }

    public List<GameDocument> getGameDocuments(String repo) {
        if (datastore == null) {
            return List.of();
        }
        Snapshot current = getOrLoadSnapshot();
        List<GameDocument> docs = current.documents();
        if (docs.isEmpty() || docs.get(0).repo().equals(repo)) {
            return docs;
        }
        List<GameDocument> relabeled = new ArrayList<>(docs.size());
        for (GameDocument d : docs) {
            relabeled.add(new GameDocument(
                repo, d.key(), d.gameName(), d.version(), d.numRoles(),
                d.roleNames(), d.hasStylesheet(), d.hasHumanUi(), d.rulesheet(), d.description()
            ));
        }
        return List.copyOf(relabeled);
    }

    /**
     * Triggers an asynchronous warmup scan on startup so the first user request
     * does not pay a cold Cloud Datastore scan latency penalty.
     */
    public void warmAsync() {
        if (datastore == null) {
            return;
        }
        triggerBackgroundRefresh();
    }

    public Optional<BaseGameStore.ResourceResponse> get(String subPath) {
        if ("/games".equals(subPath)) {
            subPath = "/games/";
        }
        if (subPath == null || !subPath.startsWith("/games/")) {
            return Optional.empty();
        }
        String rel = subPath.substring("/games/".length());
        if (rel.contains("..") || rel.contains("\\") || rel.contains("\0")) {
            return Optional.empty();
        }

        Snapshot snap = getOrLoadSnapshot();
        if (rel.isEmpty()) {
            return Optional.of(new BaseGameStore.ResourceResponse(snap.keyListJson(), "application/json; charset=utf-8"));
        }
        if (rel.equals("metadata")) {
            return Optional.of(new BaseGameStore.ResourceResponse(snap.allMetadataJson(), "application/json; charset=utf-8"));
        }

        int lastSlash = rel.lastIndexOf('/');
        if (lastSlash < 0) {
            return Optional.empty();
        }
        String gameKey = rel.substring(0, lastSlash);
        String resource = rel.substring(lastSlash + 1);
        if (gameKey.endsWith("/v0")) {
            gameKey = gameKey.substring(0, gameKey.length() - 3);
        }

        CachedEntry entry = snap.byKey().get(gameKey);
        if (entry == null) {
            if (isNegativelyCached(gameKey)) {
                return Optional.empty();
            }
            entry = loadSingleFromDatastore(gameKey).orElse(null);
            if (entry == null) {
                recordNegativeCache(gameKey);
                return Optional.empty();
            }
        }

        if (resource.isEmpty() || resource.equals("METADATA")) {
            return Optional.of(new BaseGameStore.ResourceResponse(entry.metadataBytes(), "application/json; charset=utf-8"));
        }
        if (resource.equals("rulesheet.kif")) {
            return Optional.of(new BaseGameStore.ResourceResponse(
                entry.rulesheet().getBytes(StandardCharsets.UTF_8),
                "text/plain; charset=utf-8"
            ));
        }
        if (resource.equals("description.txt") && !entry.description().isEmpty()) {
            return Optional.of(new BaseGameStore.ResourceResponse(
                entry.description().getBytes(StandardCharsets.UTF_8),
                "text/plain; charset=utf-8"
            ));
        }
        return Optional.empty();
    }

    private Snapshot getOrLoadSnapshot() {
        Snapshot current = snapshot;
        if (current != null) {
            if (current.loadedAt().equals(Instant.EPOCH)
                || Duration.between(current.loadedAt(), Instant.now()).compareTo(CACHE_TTL) >= 0) {
                triggerBackgroundRefresh();
            }
            return current;
        }
        return startOrJoinColdLoad().join();
    }

    private java.util.concurrent.CompletableFuture<Snapshot> startOrJoinColdLoad() {
        java.util.concurrent.CompletableFuture<Snapshot> existing = inFlightLoad.get();
        if (existing != null) {
            return existing;
        }
        java.util.concurrent.CompletableFuture<Snapshot> created = new java.util.concurrent.CompletableFuture<>();
        if (!inFlightLoad.compareAndSet(null, created)) {
            java.util.concurrent.CompletableFuture<Snapshot> racer = inFlightLoad.get();
            if (racer != null) {
                return racer;
            }
            return java.util.concurrent.CompletableFuture.completedFuture(snapshot != null ? snapshot : emptySnapshot());
        }
        Thread worker = new Thread(() -> {
            try {
                Snapshot loaded = loadAll();
                if (loaded != null) {
                    snapshot = loaded;
                }
                created.complete(snapshot != null ? snapshot : emptySnapshot());
            } catch (Throwable t) {
                LOG.warn("Cold load failed for {}: {}", entityKind, t.getMessage());
                created.complete(snapshot != null ? snapshot : emptySnapshot());
            } finally {
                inFlightLoad.compareAndSet(created, null);
                refreshing.set(false);
            }
        }, "ggp-repo-cold-load-" + entityKind);
        worker.setDaemon(true);
        worker.start();
        return created;
    }

    private void triggerBackgroundRefresh() {
        if (datastore == null) {
            return;
        }
        if (snapshot == null) {
            if (refreshing.compareAndSet(false, true)) {
                startOrJoinColdLoad();
            }
            return;
        }
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                Snapshot loaded = loadAll();
                if (loaded != null && (!loaded.loadedAt().equals(Instant.EPOCH) || snapshot == null)) {
                    snapshot = loaded;
                }
            } finally {
                refreshing.set(false);
            }
        }, "ggp-repo-refresh-" + entityKind);
        worker.setDaemon(true);
        worker.start();
    }

    private Snapshot loadAll() {
        if (datastore == null) {
            return emptySnapshot();
        }
        try {
            Map<String, CachedEntry> map = new LinkedHashMap<>();
            Query<Entity> query = Query.newEntityQueryBuilder().setKind(entityKind).build();
            QueryResults<Entity> results = datastore.run(query);
            List<Entity> entities = new ArrayList<>();
            while (results.hasNext()) {
                entities.add(results.next());
            }
            entities.sort((a, b) -> keyNameOf(a).compareTo(keyNameOf(b)));

            ObjectNode allMeta = MAPPER.createObjectNode();
            List<String> keys = new ArrayList<>(entities.size());
            List<GameDocument> docs = new ArrayList<>(entities.size());
            String inferredRepo = entityKind.toLowerCase().contains("stanford") ? "stanford" : "dresden";
            for (Entity entity : entities) {
                CachedEntry entry = toEntry(entity);
                if (entry == null) {
                    continue;
                }
                map.put(entry.gameKey(), entry);
                keys.add(entry.gameKey());
                JsonNode metaNode = MAPPER.readTree(entry.metadataBytes());
                allMeta.set(entry.gameKey(), metaNode);
                int numRoles = metaNode.path("numRoles").asInt(0);
                List<String> roleNames = new ArrayList<>();
                JsonNode rolesNode = metaNode.path("roleNames");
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
                docs.add(new GameDocument(
                    inferredRepo,
                    entry.gameKey(),
                    entry.name().isBlank() ? entry.gameKey() : entry.name(),
                    0,
                    numRoles,
                    List.copyOf(roleNames),
                    false,
                    false,
                    entry.rulesheet(),
                    entry.description()
                ));
            }
            LOG.info("Loaded {} {} entities from Cloud Datastore", keys.size(), entityKind);
            return new Snapshot(
                Instant.now(),
                Collections.unmodifiableMap(map),
                MAPPER.writeValueAsBytes(keys),
                MAPPER.writeValueAsBytes(allMeta),
                List.copyOf(docs)
            );
        } catch (Exception e) {
            LOG.warn("Failed loading {} from Cloud Datastore: {}", entityKind, e.getMessage());
            if (snapshot != null) {
                return snapshot;
            }
            return new Snapshot(
                Instant.EPOCH,
                Map.of(),
                "[]".getBytes(StandardCharsets.UTF_8),
                "{}".getBytes(StandardCharsets.UTF_8),
                List.of()
            );
        }
    }

    private Optional<CachedEntry> loadSingleFromDatastore(String gameKey) {
        if (datastore == null || gameKey.isBlank()) {
            return Optional.empty();
        }
        try {
            Key key = datastore.newKeyFactory().setKind(entityKind).newKey(gameKey);
            Entity entity = datastore.get(key);
            return Optional.ofNullable(entity == null ? null : toEntry(entity));
        } catch (Exception e) {
            LOG.warn("Failed reading {} key {}: {}", entityKind, gameKey, e.getMessage());
            return Optional.empty();
        }
    }

    private CachedEntry toEntry(Entity entity) {
        String gameKey = keyNameOf(entity);
        if (gameKey.isEmpty()) {
            return null;
        }
        String name = DatastoreClients.getStringOrDefault(entity, "name", "");
        String curator = DatastoreClients.getStringOrDefault(entity, "curator", "");
        String rulesheet = DatastoreClients.getStringOrDefault(entity, "rulesheet", "");
        String description = DatastoreClients.getStringOrDefault(entity, "description", "");
        if (rulesheet.isEmpty()) {
            return null;
        }

        ObjectNode meta = MAPPER.createObjectNode();
        meta.put("version", 0);
        meta.put("rulesheet", "rulesheet.kif");
        if (!description.isEmpty()) {
            meta.put("description", "description.txt");
        }
        if (!curator.isEmpty()) {
            meta.put("curator", curator);
        }
        if (!name.isEmpty()) {
            meta.put("gameName", name);
        }
        try {
            MetadataCompleter.completeFromRulesheet(meta, rulesheet);
        } catch (RuntimeException e) {
            LOG.warn("Could not compute roles for {} {}: {}", entityKind, gameKey, e.getMessage());
        }

        try {
            byte[] metaBytes = MAPPER.writeValueAsBytes(meta);
            return new CachedEntry(gameKey, name, curator, rulesheet, description, metaBytes);
        } catch (Exception e) {
            return null;
        }
    }

    private static String keyNameOf(Entity entity) {
        Key key = entity.getKey();
        if (key != null && key.hasName()) {
            return key.getName();
        }
        return DatastoreClients.getStringOrDefault(entity, "gameKey", "");
    }

    private static Snapshot emptySnapshot() {
        return new Snapshot(
            Instant.now(),
            Map.of(),
            "[]".getBytes(StandardCharsets.UTF_8),
            "{}".getBytes(StandardCharsets.UTF_8),
            List.of()
        );
    }
}
