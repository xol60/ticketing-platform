package com.ticketing.ticket.config;

import com.github.benmanes.caffeine.cache.CacheLoader;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import com.ticketing.common.cache.JitteredExpiry;
import com.ticketing.ticket.cache.TicketReadThrough;
import com.ticketing.ticket.client.PricingClient;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.cache.support.SimpleCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * L1 caches: Caffeine, in-process, one copy per pod.
 *
 * <pre>
 *   tickets            ticketId → TicketResponse        max 2 000   (L2, then DB)
 *   tickets-event      eventId  → List&lt;TicketResponse&gt;  max   500   (L2, then DB)
 *   event-multiplier   eventId  → surge multiplier      max 10 000  (pricing-service)
 * </pre>
 *
 * <h3>Refresh ahead of expiry</h3>
 * An entry younger than {@code refreshSeconds} is served as is. Past that age,
 * the next read still gets the cached value at once, and starts one background
 * reload of that entry; later reads keep getting the old value until the
 * reload lands. So a hot key is replaced before it expires, and no request
 * waits for it. An entry past its lifetime is gone: the next read is a miss
 * and loads it itself, as before (the {@code @Cacheable(sync = true)} methods
 * still make concurrent misses on one key wait for a single load).
 *
 * <p>A key nobody reads is never refreshed: it just expires.
 *
 * <h3>Jittered lifetime</h3>
 * Each entry lives {@code ttlSeconds × (1 ± jitter)}, drawn when it is written
 * ({@link JitteredExpiry}), not a fixed {@code ttlSeconds}: entries loaded
 * together (after a restart) then expire spread out instead of in one burst.
 * Reading an entry never extends its life.
 *
 * <h3>When a reload fails or finds nothing</h3>
 * <ul>
 *   <li>It throws (database or pricing-service down): the old value stays, until
 *       {@code ttlSeconds}. The loader logs one line; Caffeine's own warning,
 *       a full stack trace, is silenced in application.yml.
 *   <li>It returns null (the ticket was deleted): the entry is removed.
 *   <li>The entry is evicted or overwritten while the reload runs (a write's
 *       {@code @CacheEvict}): Caffeine discards the reload's result, so it
 *       cannot put back data that the write has just made stale.
 * </ul>
 *
 * <h3>Refresh threads</h3>
 * Reloads run on a small pool of their own, not on Caffeine's default
 * {@code ForkJoinPool.commonPool()}: a slow pricing-service then ties up only
 * these threads, and at most {@code refreshThreads} reloads run at once,
 * however many keys come due together.
 *
 * <p>L2 (Redis) is managed in {@link com.ticketing.ticket.cache.TicketL2Cache}.
 */
@Slf4j
@Configuration
@EnableCaching
public class CacheConfig {

    public static final String TICKETS          = "tickets";
    public static final String TICKETS_EVENT    = "tickets-event";
    public static final String EVENT_MULTIPLIER = "event-multiplier";

    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService l1RefreshExecutor(TicketCacheProperties properties) {
        AtomicInteger count = new AtomicInteger();
        return Executors.newFixedThreadPool(properties.getL1().getRefreshThreads(), task -> {
            Thread thread = new Thread(task, "l1-refresh-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    @Bean
    public CacheManager cacheManager(TicketCacheProperties properties,
                                     TicketReadThrough readThrough,
                                     PricingClient pricingClient,
                                     ExecutorService l1RefreshExecutor) {
        Duration refresh = properties.getL1().refresh();
        JitteredExpiry expiry = new JitteredExpiry(properties.getL1().ttl(), properties.getJitter());
        Ticker ticker = Ticker.systemTicker();

        var manager = new SimpleCacheManager();
        manager.setCaches(List.of(
                l1Cache(TICKETS, 2_000, refresh, expiry,
                        ticketOrNull(readThrough), l1RefreshExecutor, ticker),
                l1Cache(TICKETS_EVENT, 500, refresh, expiry,
                        readThrough::eventTickets, l1RefreshExecutor, ticker),
                // Must be the uncached call: see PricingClient#fetchMultiplier.
                l1Cache(EVENT_MULTIPLIER, 10_000, refresh, expiry,
                        pricingClient::fetchMultiplier, l1RefreshExecutor, ticker)));
        return manager;
    }

    /** A deleted ticket reloads as null, which removes its entry. */
    private static Function<String, Object> ticketOrNull(TicketReadThrough readThrough) {
        return ticketId -> {
            try {
                return readThrough.ticket(ticketId);
            } catch (EntityNotFoundException e) {
                return null;
            }
        };
    }

    /** Package-private so tests can drive time ({@code ticker}) and run reloads inline. */
    static CaffeineCache l1Cache(String name, long maximumSize, Duration refresh, JitteredExpiry expiry,
                                 Function<String, Object> source, Executor refreshExecutor,
                                 Ticker ticker) {
        LoadingCache<Object, Object> cache = Caffeine.newBuilder()
                .expireAfter(expiry)
                .refreshAfterWrite(refresh)
                .maximumSize(maximumSize)
                .ticker(ticker)
                .recordStats()
                .build(new RefreshLoader(name, source, refreshExecutor));
        return new CaffeineCache(name, cache);
    }

    /**
     * Caffeine's loader for one region. On a miss Spring's {@code sync} path
     * loads through the {@code @Cacheable} method itself; this class is what
     * Caffeine calls to reload an entry in the background.
     */
    static final class RefreshLoader implements CacheLoader<Object, Object> {

        private final String                   region;
        private final Function<String, Object> source;
        private final Executor                 executor;

        RefreshLoader(String region, Function<String, Object> source, Executor executor) {
            this.region   = region;
            this.source   = source;
            this.executor = executor;
        }

        @Override
        public Object load(Object key) {
            return source.apply((String) key);
        }

        /** Runs on our refresh pool; the executor Caffeine passes in is its common pool. */
        @Override
        public CompletableFuture<Object> asyncReload(Object key, Object oldValue, Executor ignored) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return load(key);
                } catch (RuntimeException e) {
                    log.warn("L1 refresh failed region={} key={}, keeping the cached value: {}",
                            region, key, e.toString());
                    throw e;
                }
            }, executor);
        }
    }
}
