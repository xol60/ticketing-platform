package com.ticketing.ticket.watchdog;

import com.ticketing.ticket.config.HotnessProperties;
import com.ticketing.ticket.kafka.EventHotnessPublisher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Runs the view counter and the watchdog against a real Redis. Time is passed
 * in explicitly, so half an hour of traffic runs in a few seconds; Redis TTLs
 * still run on the wall clock, but they only clean up keys the window no
 * longer reads.
 */
@Testcontainers
class EventHotnessWatchdogTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);

    static LettuceConnectionFactory factory;
    static StringRedisTemplate redis;

    /** On a bucket boundary (divisible by 10), so bucket arithmetic stays readable. */
    static final Instant T0 = Instant.ofEpochSecond(1_800_000_000L);
    static final String EVT = "evt-1";

    final HotnessProperties props = new HotnessProperties();
    final EventHotnessPublisher publisher = mock(EventHotnessPublisher.class);
    EventViewCounter counter;
    EventHotnessWatchdog watchdog;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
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
        counter  = new EventViewCounter(redis, props);
        watchdog = new EventHotnessWatchdog(redis, publisher, props);
    }

    /** {@code n} views spread evenly over {@code seconds} seconds starting at {@code from}. */
    private void views(String eventId, Instant from, int seconds, int n) {
        for (int i = 0; i < n; i++) {
            counter.record(eventId, from.plusMillis(seconds * 1000L * i / n));
        }
    }

    private boolean isHot(String eventId) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(HotnessKeys.HOT_EVENTS, eventId));
    }

    private boolean hasFlag(String eventId) {
        return Boolean.TRUE.equals(redis.hasKey(HotnessKeys.hotFlag(eventId)));
    }

    // ── Counting ─────────────────────────────────────────────────────────────

    @Test
    void steadyTrickleNeverBecomesHot() {
        // One view every 30 s for 30 minutes: 2 views/min. The old counter
        // kept its TTL alive with every view and reached 50 after 25 minutes.
        for (int s = 0; s <= 30 * 60; s += 10) {
            Instant now = T0.plusSeconds(s);
            if (s % 30 == 0) counter.record(EVT, now);
            watchdog.evaluate(now);
        }

        verifyNoInteractions(publisher);
        assertThat(isHot(EVT)).isFalse();
    }

    @Test
    void onlyCompleteBucketsCount() {
        views(EVT, T0, 40, 80);   // 20 views in each of the first four buckets

        // At T0+20 the third bucket is still in progress: 40 complete, not 60.
        watchdog.evaluate(T0.plusSeconds(20));
        verifyNoInteractions(publisher);

        // At T0+30 that bucket is complete: 60 ≥ 50.
        watchdog.evaluate(T0.plusSeconds(30));
        verify(publisher).publishTransition(EVT, true, 60);
        assertThat(isHot(EVT)).isTrue();
        assertThat(hasFlag(EVT)).isTrue();

        // Still hot a tick later: no second message.
        watchdog.evaluate(T0.plusSeconds(40));
        verify(publisher, times(1)).publishTransition(anyString(), anyBoolean(), anyLong());
    }

    @Test
    void counterKeyHasTtlAndIndexRegistersOncePerBucket() {
        counter.record(EVT, T0.plusSeconds(1));
        counter.record(EVT, T0.plusSeconds(4));
        counter.record(EVT, T0.plusSeconds(9));

        String key = HotnessKeys.viewCount(EVT, HotnessKeys.bucketOf(T0.getEpochSecond(), 10));
        assertThat(redis.opsForValue().get(key)).isEqualTo("3");
        assertThat(redis.getExpire(key)).isBetween(1L, 80L);
        // Registered by the first view of the bucket only.
        assertThat(redis.opsForZSet().score(HotnessKeys.VIEWED_EVENTS, EVT))
                .isEqualTo((double) T0.plusSeconds(1).getEpochSecond());

        counter.record(EVT, T0.plusSeconds(12));   // next bucket re-registers
        assertThat(redis.opsForZSet().score(HotnessKeys.VIEWED_EVENTS, EVT))
                .isEqualTo((double) T0.plusSeconds(12).getEpochSecond());
    }

    // ── Demotion ─────────────────────────────────────────────────────────────

    @Test
    void eventWhoseViewsStopIsDemotedWithAMessage() {
        views(EVT, T0, 40, 80);
        watchdog.evaluate(T0.plusSeconds(40));     // 80 → HOT

        // Nobody views it again. The old watchdog only looked at events that
        // still had a counter, so this event's flag expired without hot=false.
        watchdog.evaluate(T0.plusSeconds(600));

        InOrder order = inOrder(publisher);
        order.verify(publisher).publishTransition(EVT, true, 80);
        order.verify(publisher).publishTransition(EVT, false, 0);
        assertThat(isHot(EVT)).isFalse();
        assertThat(hasFlag(EVT)).isFalse();
        assertThat(redis.opsForZSet().size(HotnessKeys.VIEWED_EVENTS)).isZero();
    }

    @Test
    void hysteresisKeepsEventHotBetweenThresholds() {
        views(EVT, T0, 60, 60);                    // minute 1: 60/min
        watchdog.evaluate(T0.plusSeconds(60));
        verify(publisher).publishTransition(EVT, true, 60);

        views(EVT, T0.plusSeconds(60), 60, 30);    // minute 2: 30/min, between 20 and 50
        watchdog.evaluate(T0.plusSeconds(120));
        verify(publisher, never()).publishTransition(EVT, false, 30);
        assertThat(isHot(EVT)).isTrue();
        assertThat(redis.getExpire(HotnessKeys.hotFlag(EVT))).isPositive();

        views(EVT, T0.plusSeconds(120), 60, 10);   // minute 3: 10/min ≤ 20
        watchdog.evaluate(T0.plusSeconds(180));
        verify(publisher).publishTransition(EVT, false, 10);
        assertThat(isHot(EVT)).isFalse();
    }

    @Test
    void lapsedFlagIsRestoredWhileStillHot() {
        views(EVT, T0, 60, 120);
        watchdog.evaluate(T0.plusSeconds(60));
        redis.delete(HotnessKeys.hotFlag(EVT));    // as if the watchdog stopped for > 120 s

        watchdog.evaluate(T0.plusSeconds(70));

        assertThat(hasFlag(EVT)).isTrue();
        verify(publisher, times(1)).publishTransition(anyString(), anyBoolean(), anyLong());
    }

    // ── Several pods ─────────────────────────────────────────────────────────

    @Test
    void concurrentWatchdogsPublishEachTransitionOnce() throws Exception {
        int pods = 8;
        List<String> events = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String id = "evt-race-" + i;
            events.add(id);
            views(id, T0, 40, 80);
        }

        runTogether(pods, T0.plusSeconds(40));    // every pod sees 80 and tries to promote
        runTogether(pods, T0.plusSeconds(600));   // every pod sees 0 and tries to demote

        for (String id : events) {
            verify(publisher, times(1)).publishTransition(eq(id), eq(true), anyLong());
            verify(publisher, times(1)).publishTransition(eq(id), eq(false), anyLong());
        }
    }

    private void runTogether(int pods, Instant now) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(pods);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> done = new ArrayList<>();
            for (int p = 0; p < pods; p++) {
                EventHotnessWatchdog pod = new EventHotnessWatchdog(redis, publisher, props);
                done.add(pool.submit(() -> {
                    start.await();
                    pod.evaluate(now);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : done) f.get();
        } finally {
            pool.shutdownNow();
        }
    }
}
