package com.ticketing.ticket.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.ticket.config.TicketCacheProperties;
import com.ticketing.ticket.domain.model.TicketStatus;
import com.ticketing.ticket.dto.response.TicketResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TicketL2Cache against a real Redis. Several TicketL2Cache instances on one
 * Redis behave like several pods: they share nothing but Redis.
 *
 * <p>"Aging" an entry: its age is {@code ttl − PTTL}, so lowering the key's
 * PTTL by 31 s makes it 31 s old. Fresh 30 s, lifetime 90 s, no jitter unless
 * a test sets it.
 */
@Testcontainers
class TicketL2CacheTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);

    static LettuceConnectionFactory factory;
    static RedisTemplate<String, String> redis;

    static final String ID  = "ticket-1";
    static final String KEY = TicketL2Cache.TICKET_PREFIX + ID;

    final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    final TicketCacheProperties properties = new TicketCacheProperties();
    final AtomicInteger loads = new AtomicInteger();
    TicketL2Cache cache;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        redis = template(factory);
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @BeforeEach
    void setUp() {
        try (RedisConnection c = factory.getConnection()) {
            c.serverCommands().flushAll();
        }
        properties.setJitter(0);
        cache = new TicketL2Cache(redis, objectMapper, properties);
    }

    // ── fresh / gone ─────────────────────────────────────────────────────────

    @Test
    void aMissLoadsOnceAndStoresTheEntryForItsLifetime() {
        TicketResponse got = cache.ticket(ID, source(TicketStatus.AVAILABLE));

        assertThat(got.getStatus()).isEqualTo(TicketStatus.AVAILABLE);
        assertThat(loads).hasValue(1);
        assertThat(redis.getExpire(KEY, TimeUnit.SECONDS)).isBetween(88L, 90L);
    }

    @Test
    void aFreshEntryIsServedWithoutLoading() {
        cache.ticket(ID, source(TicketStatus.AVAILABLE));
        age(KEY, Duration.ofSeconds(29));

        assertThat(cache.ticket(ID, source(TicketStatus.RESERVED)).getStatus()).isEqualTo(TicketStatus.AVAILABLE);
        assertThat(loads).hasValue(1);
    }

    // ── stale ────────────────────────────────────────────────────────────────

    @Test
    void aStaleEntryIsReloadedByTheReaderThatTakesTheLock() {
        cache.ticket(ID, source(TicketStatus.AVAILABLE));
        age(KEY, Duration.ofSeconds(31));

        TicketResponse got = cache.ticket(ID, source(TicketStatus.RESERVED));

        assertThat(got.getStatus()).isEqualTo(TicketStatus.RESERVED);      // the reloaded value
        assertThat(loads).hasValue(2);
        assertThat(redis.hasKey(TicketL2Cache.LOCK_PREFIX + KEY)).isTrue();
        assertThat(redis.getExpire(KEY, TimeUnit.SECONDS)).isBetween(88L, 90L);   // fresh again
    }

    @Test
    void whileAnotherPodHoldsTheLockAStaleEntryIsServedAtOnce() {
        cache.ticket(ID, source(TicketStatus.AVAILABLE));
        age(KEY, Duration.ofSeconds(31));
        redis.opsForValue().set(TicketL2Cache.LOCK_PREFIX + KEY, "1", Duration.ofSeconds(3));

        TicketResponse got = cache.ticket(ID, source(TicketStatus.RESERVED));

        assertThat(got.getStatus()).isEqualTo(TicketStatus.AVAILABLE);     // stale, no wait
        assertThat(loads).hasValue(1);
    }

    @Test
    void eightPodsReadingOneStaleKeyReloadItOnce() throws Exception {
        cache.ticket(ID, source(TicketStatus.AVAILABLE));
        age(KEY, Duration.ofSeconds(31));
        loads.set(0);

        int pods = 8, threadsPerPod = 5;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(pods * threadsPerPod);
        List<Future<TicketResponse>> results = new ArrayList<>();
        for (int p = 0; p < pods; p++) {
            TicketL2Cache pod = new TicketL2Cache(redis, objectMapper, properties);
            for (int t = 0; t < threadsPerPod; t++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return pod.ticket(ID, slowSource(TicketStatus.RESERVED));
                }));
            }
        }
        go.countDown();

        long startedAt = System.nanoTime();
        for (Future<TicketResponse> r : results) {
            assertThat(r.get(5, TimeUnit.SECONDS)).isNotNull();
        }
        pool.shutdown();

        assertThat(loads).hasValue(1);                                     // one reload for 40 readers
        assertThat(cache.ticket(ID, source(TicketStatus.CONFIRMED)).getStatus())
                .isEqualTo(TicketStatus.RESERVED);                         // and it landed, fresh
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void ifTheReloadFailsTheStaleEntryIsServed() {
        cache.ticket(ID, source(TicketStatus.AVAILABLE));
        age(KEY, Duration.ofSeconds(31));

        TicketResponse got = cache.ticket(ID, () -> {
            throw new IllegalStateException("database down");
        });

        assertThat(got.getStatus()).isEqualTo(TicketStatus.AVAILABLE);
    }

    @Test
    void aReloadThatFindsNothingDeletesTheEntry() {
        cache.ticket(ID, source(TicketStatus.AVAILABLE));
        age(KEY, Duration.ofSeconds(31));

        assertThat(cache.ticket(ID, () -> null)).isNull();                 // the ticket was deleted
        assertThat(redis.hasKey(KEY)).isFalse();
    }

    // ── gone ─────────────────────────────────────────────────────────────────

    @Test
    void aMissWhoseLoadFailsPassesTheErrorOn() {
        assertThatThrownBy(() -> cache.ticket(ID, () -> {
            throw new IllegalStateException("database down");
        })).hasMessage("database down");
    }

    @Test
    void anEntryThatIsNotAnEnvelopeIsAMiss() {
        redis.opsForValue().set(KEY, "{\"id\":\"ticket-1\",\"status\":\"AVAILABLE\"}");   // old plain format

        assertThat(cache.ticket(ID, source(TicketStatus.RESERVED)).getStatus()).isEqualTo(TicketStatus.RESERVED);
        assertThat(loads).hasValue(1);
    }

    @Test
    void anEmptyEventListIsCachedLikeAnyOther() {
        String eventKey = TicketL2Cache.EVENT_PREFIX + "event-1";
        cache.eventTickets("event-1", () -> { loads.incrementAndGet(); return List.of(); });

        assertThat(cache.eventTickets("event-1", () -> { loads.incrementAndGet(); return List.of(); })).isEmpty();
        assertThat(loads).hasValue(1);
        assertThat(redis.hasKey(eventKey)).isTrue();
    }

    @Test
    void withRedisDownEveryReadGoesToTheSource() {
        var config = LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(300)).build();
        var down = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 1), config);
        down.afterPropertiesSet();
        down.start();
        try {
            TicketL2Cache noRedis = new TicketL2Cache(template(down), objectMapper, properties);
            assertThat(noRedis.ticket(ID, source(TicketStatus.AVAILABLE)).getStatus())
                    .isEqualTo(TicketStatus.AVAILABLE);
            assertThat(loads).hasValue(1);
        } finally {
            down.destroy();
        }
    }

    // ── jitter ───────────────────────────────────────────────────────────────

    @Test
    void lifetimesAndFreshPeriodsAreJittered() throws Exception {
        properties.setJitter(0.10);
        for (int i = 0; i < 200; i++) {
            cache.ticket("t" + i, source(TicketStatus.AVAILABLE));
        }
        long minTtl = Long.MAX_VALUE, maxTtl = 0, minFresh = Long.MAX_VALUE, maxFresh = 0;
        for (int i = 0; i < 200; i++) {
            var envelope = objectMapper.readTree(redis.opsForValue().get(TicketL2Cache.TICKET_PREFIX + "t" + i));
            minTtl   = Math.min(minTtl, envelope.get("ttl").asLong());
            maxTtl   = Math.max(maxTtl, envelope.get("ttl").asLong());
            minFresh = Math.min(minFresh, envelope.get("fresh").asLong());
            maxFresh = Math.max(maxFresh, envelope.get("fresh").asLong());
        }
        assertThat(minTtl).isGreaterThanOrEqualTo(81_000);
        assertThat(maxTtl).isLessThanOrEqualTo(99_000);
        assertThat(maxTtl - minTtl).isGreaterThan(10_000);                 // really spread, not one value
        assertThat(minFresh).isGreaterThanOrEqualTo(27_000);
        assertThat(maxFresh).isLessThanOrEqualTo(33_000);
        assertThat(maxFresh - minFresh).isGreaterThan(3_000);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    static RedisTemplate<String, String> template(LettuceConnectionFactory f) {
        var t = new RedisTemplate<String, String>();     // as RedisConfig builds it
        t.setConnectionFactory(f);
        t.setKeySerializer(new StringRedisSerializer());
        t.setValueSerializer(new StringRedisSerializer());
        t.setHashKeySerializer(new StringRedisSerializer());
        t.setHashValueSerializer(new StringRedisSerializer());
        t.afterPropertiesSet();
        return t;
    }

    Supplier<TicketResponse> source(TicketStatus status) {
        return () -> {
            loads.incrementAndGet();
            return ticket(status);
        };
    }

    /** A database read that takes 200 ms. */
    Supplier<TicketResponse> slowSource(TicketStatus status) {
        return () -> {
            loads.incrementAndGet();
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ticket(status);
        };
    }

    static TicketResponse ticket(TicketStatus status) {
        TicketResponse t = new TicketResponse();
        t.setId(ID);
        t.setEventId("event-1");
        t.setStatus(status);
        return t;
    }

    /** Makes the entry {@code age} old: age = ttl − PTTL. */
    void age(String key, Duration age) {
        try {
            long ttl = objectMapper.readTree(redis.opsForValue().get(key)).get("ttl").asLong();
            redis.expire(key, Duration.ofMillis(ttl - age.toMillis()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
