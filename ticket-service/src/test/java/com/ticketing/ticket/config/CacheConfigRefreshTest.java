package com.ticketing.ticket.config;

import com.github.benmanes.caffeine.cache.Ticker;
import com.ticketing.common.cache.JitteredExpiry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.caffeine.CaffeineCache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The L1 caches built by {@link CacheConfig#l1Cache}, read the way
 * {@code @Cacheable(sync = true)} reads them: {@code get(key, valueLoader)}.
 * Time is a fake ticker, so "21 s later" is instant and exact.
 * Refresh 20 s; lifetime 30 s with no jitter, except where a test says so.
 */
class CacheConfigRefreshTest {

    static final String KEY = "event-1";

    final FakeTicker ticker = new FakeTicker();
    static final Duration REFRESH = Duration.ofSeconds(20);
    static final JitteredExpiry FIXED_30S = new JitteredExpiry(Duration.ofSeconds(30), 0);
    final AtomicInteger reloads = new AtomicInteger();
    ExecutorService pool;

    @AfterEach
    void stopPool() {
        if (pool != null) pool.shutdownNow();
    }

    /** Reloads run inline on the reading thread: the result is in place when get() returns. */
    CaffeineCache inlineCache(Function<String, Object> source) {
        return CacheConfig.l1Cache("test", 100, REFRESH, FIXED_30S, source, Runnable::run, ticker);
    }

    /** What a miss through the @Cacheable method loads. */
    static Object firstLoad() {
        return "v0";
    }

    @Test
    void beforeTheRefreshMarkNothingReloads() {
        CaffeineCache cache = inlineCache(key -> { reloads.incrementAndGet(); return "v1"; });
        cache.get(KEY, CacheConfigRefreshTest::firstLoad);

        ticker.advance(Duration.ofSeconds(19));

        assertThat(cache.get(KEY, CacheConfigRefreshTest::firstLoad)).isEqualTo("v0");
        assertThat(reloads).hasValue(0);
    }

    @Test
    void pastTheRefreshMarkReadersGetTheOldValueWhileOneReloadRuns() throws Exception {
        CountDownLatch reloadMayFinish = new CountDownLatch(1);
        pool = Executors.newFixedThreadPool(2);
        CaffeineCache cache = CacheConfig.l1Cache("test", 100, REFRESH, FIXED_30S, key -> {
            reloads.incrementAndGet();
            await(reloadMayFinish);                       // the source is slow
            return "v1";
        }, pool, ticker);
        cache.get(KEY, CacheConfigRefreshTest::firstLoad);
        ticker.advance(Duration.ofSeconds(21));

        // 20 concurrent requests while the reload is still running
        ExecutorService readers = Executors.newFixedThreadPool(20);
        List<Future<Object>> results = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            results.add(readers.submit(() -> cache.get(KEY, CacheConfigRefreshTest::firstLoad)));
        }
        for (Future<Object> r : results) {
            assertThat(r.get(2, TimeUnit.SECONDS)).isEqualTo("v0");   // nobody waited for the reload
        }
        readers.shutdown();
        assertThat(reloads).hasValue(1);                               // one reload, not twenty

        reloadMayFinish.countDown();
        waitUntil(() -> "v1".equals(cache.getNativeCache().getIfPresent(KEY)));
        assertThat(reloads).hasValue(1);
    }

    @Test
    void aFailedReloadKeepsTheOldValueUntilTheTtl() {
        CaffeineCache cache = inlineCache(key -> {
            reloads.incrementAndGet();
            throw new IllegalStateException("pricing-service down");
        });
        cache.get(KEY, CacheConfigRefreshTest::firstLoad);

        ticker.advance(Duration.ofSeconds(21));
        assertThat(cache.get(KEY, CacheConfigRefreshTest::firstLoad)).isEqualTo("v0");
        assertThat(reloads).hasValue(1);
        assertThat(cache.getNativeCache().getIfPresent(KEY)).isEqualTo("v0");   // still there

        ticker.advance(Duration.ofSeconds(10));                                  // 31 s: past the TTL
        assertThat(cache.get(KEY, () -> "loaded-by-the-request")).isEqualTo("loaded-by-the-request");
    }

    @Test
    void aReloadThatFindsNothingRemovesTheEntry() {
        CaffeineCache cache = inlineCache(key -> null);   // e.g. the ticket was deleted
        cache.get(KEY, CacheConfigRefreshTest::firstLoad);

        ticker.advance(Duration.ofSeconds(21));
        cache.get(KEY, CacheConfigRefreshTest::firstLoad);

        assertThat(cache.getNativeCache().getIfPresent(KEY)).isNull();
    }

    @Test
    void anEvictDuringTheReloadDiscardsTheReloadsResult() throws Exception {
        CountDownLatch reloadStarted   = new CountDownLatch(1);
        CountDownLatch reloadMayFinish = new CountDownLatch(1);
        pool = Executors.newSingleThreadExecutor();
        CaffeineCache cache = CacheConfig.l1Cache("test", 100, REFRESH, FIXED_30S, key -> {
            reloadStarted.countDown();
            await(reloadMayFinish);
            return "stale-read-before-the-write";
        }, pool, ticker);
        cache.get(KEY, CacheConfigRefreshTest::firstLoad);
        ticker.advance(Duration.ofSeconds(21));

        cache.get(KEY, CacheConfigRefreshTest::firstLoad);   // starts the reload
        await(reloadStarted);
        cache.evict(KEY);                                     // a write's @CacheEvict
        reloadMayFinish.countDown();

        pool.shutdown();
        assertThat(pool.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(50);                                     // let Caffeine apply the outcome
        assertThat(cache.getNativeCache().getIfPresent(KEY)).isNull();
    }

    @Test
    void withJitterEveryEntryIsStillThereAtItsRefreshMark() {
        // 30 s ± 10 %: lifetimes 27–33 s, all after the 20 s refresh mark
        CaffeineCache cache = CacheConfig.l1Cache("test", 1_000, REFRESH,
                new JitteredExpiry(Duration.ofSeconds(30), 0.10),
                key -> { reloads.incrementAndGet(); return "v1"; }, Runnable::run, ticker);
        for (int i = 0; i < 500; i++) cache.get("k" + i, CacheConfigRefreshTest::firstLoad);

        ticker.advance(Duration.ofSeconds(21));
        for (int i = 0; i < 500; i++) {
            // Not "MISS": no entry expired before its refresh mark. (The reload
            // runs inline here, so Caffeine hands back the reloaded "v1" at once.)
            assertThat(cache.get("k" + i, () -> "MISS")).isEqualTo("v1");
        }
        assertThat(reloads).hasValue(500);                                    // and each one refreshed
    }

    @Test
    void withJitterEntriesLoadedTogetherExpireSpreadOut() {
        CaffeineCache cache = CacheConfig.l1Cache("test", 1_000, REFRESH,
                new JitteredExpiry(Duration.ofSeconds(30), 0.10),
                key -> "v1", Runnable::run, ticker);
        for (int i = 0; i < 500; i++) cache.get("k" + i, CacheConfigRefreshTest::firstLoad);

        ticker.advance(Duration.ofSeconds(30));   // nobody read them in between: no refresh
        long alive = java.util.stream.IntStream.range(0, 500)
                .filter(i -> cache.getNativeCache().getIfPresent("k" + i) != null).count();
        assertThat(alive).isBetween(175L, 325L);  // about half; fixed 30 s would be 0 or 500
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    static final class FakeTicker implements Ticker {
        private final AtomicLong nanos = new AtomicLong();

        @Override
        public long read() {
            return nanos.get();
        }

        void advance(Duration d) {
            nanos.addAndGet(d.toNanos());
        }
    }

    static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("latch timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("condition not met within 2 s");
            Thread.sleep(10);
        }
    }
}
