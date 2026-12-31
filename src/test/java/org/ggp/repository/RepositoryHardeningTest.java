package org.ggp.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import com.google.cloud.datastore.KeyFactory;
import com.google.cloud.datastore.Query;
import com.google.cloud.datastore.QueryResults;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RepositoryHardeningTest {
    private static Datastore stubDatastore(
        AtomicInteger runCount,
        AtomicInteger getCount,
        CountDownLatch scanEntered,
        CountDownLatch allowScanFinish,
        boolean failFirstScan
    ) {
        KeyFactory kf = new KeyFactory("test-project");
        return (Datastore) Proxy.newProxyInstance(
            Datastore.class.getClassLoader(),
            new Class<?>[]{Datastore.class},
            (proxy, method, args) -> {
                String name = method.getName();
                if ("newKeyFactory".equals(name)) {
                    return new KeyFactory("test-project");
                }
                if ("run".equals(name) && args != null && args[0] instanceof Query<?>) {
                    int call = runCount.incrementAndGet();
                    if (scanEntered != null) {
                        scanEntered.countDown();
                    }
                    if (allowScanFinish != null) {
                        allowScanFinish.await(5, TimeUnit.SECONDS);
                    }
                    if (failFirstScan && call == 1) {
                        throw new RuntimeException("transient datastore failure");
                    }
                    return emptyQueryResults();
                }
                if ("get".equals(name) && args != null && args[0] instanceof Key) {
                    getCount.incrementAndGet();
                    return null;
                }
                return null;
            }
        );
    }

    @SuppressWarnings("unchecked")
    private static QueryResults<Entity> emptyQueryResults() {
        return (QueryResults<Entity>) Proxy.newProxyInstance(
            QueryResults.class.getClassLoader(),
            new Class<?>[]{QueryResults.class},
            (proxy, method, args) -> {
                if ("hasNext".equals(method.getName())) {
                    return false;
                }
                return null;
            }
        );
    }

    @Test
    void coldStartCoalescesWarmAsyncAndConcurrentRequestsIntoSingleScan() throws Exception {
        AtomicInteger runCount = new AtomicInteger();
        AtomicInteger getCount = new AtomicInteger();
        CountDownLatch scanEntered = new CountDownLatch(1);
        CountDownLatch allowScanFinish = new CountDownLatch(1);
        Datastore ds = stubDatastore(runCount, getCount, scanEntered, allowScanFinish, false);
        DatastoreGameStore store = new DatastoreGameStore(ds, "CachedDresdenGame");

        store.warmAsync();
        assertTrue(scanEntered.await(5, TimeUnit.SECONDS));

        CompletableFuture<?> req1 = CompletableFuture.runAsync(() -> store.get("/games/"));
        CompletableFuture<?> req2 = CompletableFuture.runAsync(() -> store.get("/games/metadata"));
        Thread.sleep(50);
        allowScanFinish.countDown();
        CompletableFuture.allOf(req1, req2).get(5, TimeUnit.SECONDS);

        assertEquals(1, runCount.get(), "warmAsync + concurrent cold reads must perform exactly 1 Datastore scan");

        // Negative caching: missing game lookup hits Datastore once, then returns cached empty
        assertTrue(store.get("/games/noSuchGame/METADATA").isEmpty());
        assertTrue(store.get("/games/noSuchGame/METADATA").isEmpty());
        assertEquals(1, getCount.get(), "Negative cache must suppress repeated Datastore lookups");
    }

    @Test
    void failedColdLoadStoresEpochAndRetriesOnNextRequest() throws Exception {
        AtomicInteger runCount = new AtomicInteger();
        AtomicInteger getCount = new AtomicInteger();
        Datastore ds = stubDatastore(runCount, getCount, null, null, true);
        DatastoreGameStore store = new DatastoreGameStore(ds, "CachedStanfordGame");

        // First call fails -> returns empty snapshot stamped Instant.EPOCH
        assertTrue(store.get("/games/").isPresent());
        assertEquals(Instant.EPOCH, store.snapshotLoadedAt());
        assertEquals(1, runCount.get());

        // Subsequent call triggers background retry and recovers loadedAt > EPOCH
        store.get("/games/");
        long deadline = System.currentTimeMillis() + 5_000L;
        while (store.snapshotLoadedAt().equals(Instant.EPOCH) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(store.snapshotLoadedAt().isAfter(Instant.EPOCH), "Store must retry and recover after Instant.EPOCH failure");
        assertEquals(2, runCount.get());
    }

    @Test
    void overflowingGameVersionReturnsEmptyInsteadOfThrowing() throws Exception {
        BaseGameStore store = new BaseGameStore(
            Path.of("war/root").toAbsolutePath().normalize(),
            "https://games.ggp.org/base"
        );
        assertTrue(store.get("/games/ticTacToe/v99999999999999999999999/", "https").isEmpty());
    }
}
