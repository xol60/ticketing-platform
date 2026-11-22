package com.ticketing.ticket.watchdog;

import com.ticketing.ticket.config.HotnessProperties;
import com.ticketing.ticket.kafka.EventHotnessPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Every {@code tickSeconds}, marks events HOT or not HOT from their views
 * over the last {@code windowSeconds}, and publishes each change.
 *
 * <h3>One tick</h3>
 * <ol>
 *   <li><b>Candidates</b>: events viewed recently
 *       ({@code hotness:viewed-events}) plus events currently HOT
 *       ({@code hotness:hot-events}). HOT events are always included, so an
 *       event whose views stop entirely is still evaluated and demoted.
 *   <li><b>Rate</b>: the last {@code windowSeconds / bucketSeconds} complete
 *       buckets of each candidate, read with MGET and added up. The bucket in
 *       progress is skipped because it covers only part of its time.
 *   <li><b>Transition</b>, with hysteresis (enter &gt; exit):
 *     <ul>
 *       <li>not HOT and rate ≥ enter → SADD, set the flag, publish hot=true;
 *       <li>HOT and rate ≤ exit → SREM, delete the flag, publish hot=false;
 *       <li>HOT otherwise → set the flag again, which renews its TTL and
 *           restores it if it lapsed.
 *     </ul>
 * </ol>
 *
 * <h3>Several pods</h3>
 * Every ticket-service pod runs this tick against the same Redis. SADD and
 * SREM return 1 only to the caller that actually changed the set, so only
 * that pod publishes; the others get 0 and skip.
 *
 * <h3>Failures</h3>
 * A Redis error aborts the whole tick. It is never read as "zero views",
 * which would demote every HOT event at once. If the watchdog stops, the
 * flag TTL makes readers stop seeing HOT within {@code flagTtlSeconds}.
 * When it comes back, {@code hotness:hot-events} still lists those events,
 * so they are demoted with a hot=false message instead of being dropped
 * silently.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EventHotnessWatchdog {

    /** Most recently viewed events evaluated per tick. HOT events are evaluated on top of this. */
    private static final int MAX_VIEWED_PER_TICK = 5_000;
    /** Keys per MGET, so one tick never sends a single huge command. */
    private static final int MGET_BATCH = 1_000;

    private final StringRedisTemplate   redisTemplate;
    private final EventHotnessPublisher publisher;
    private final HotnessProperties     props;

    /** Disabled in tests where the @Scheduled tick is noise. */
    @Value("${hotness.watchdog-enabled:true}")
    private boolean watchdogEnabled;

    @Scheduled(fixedDelayString = "${hotness.tick-seconds:10}000")
    public void tick() {
        if (!watchdogEnabled) return;
        try {
            evaluate(Instant.now());
        } catch (Exception e) {
            log.warn("HotnessWatchdog: tick skipped: {}", e.getMessage());
        }
    }

    void evaluate(Instant now) {
        long second = now.getEpochSecond();

        // ── 1. Candidates ────────────────────────────────────────────────────
        // An event registered before this cutoff has no bucket left in the
        // window, so it can no longer add a view: drop it from the index.
        redisTemplate.opsForZSet().removeRangeByScore(HotnessKeys.VIEWED_EVENTS,
                0, second - props.getWindowSeconds() - props.getBucketSeconds());
        Set<String> viewed = redisTemplate.opsForZSet()
                .reverseRange(HotnessKeys.VIEWED_EVENTS, 0, MAX_VIEWED_PER_TICK - 1);
        Set<String> hot = redisTemplate.opsForSet().members(HotnessKeys.HOT_EVENTS);
        if (viewed == null || hot == null) {
            throw new IllegalStateException("Redis returned no reply");
        }

        Set<String> candidates = new LinkedHashSet<>(hot);
        candidates.addAll(viewed);
        if (candidates.isEmpty()) return;

        // ── 2. Views per minute ──────────────────────────────────────────────
        Map<String, Long> rates = viewsPerMinute(candidates, second);

        // ── 3. Transitions ───────────────────────────────────────────────────
        Duration flagTtl = Duration.ofSeconds(props.getFlagTtlSeconds());
        int promoted = 0, demoted = 0;
        for (String eventId : candidates) {
            long    rate   = rates.get(eventId);
            boolean wasHot = hot.contains(eventId);

            if (!wasHot && rate >= props.getEnterThreshold()) {
                if (changed(redisTemplate.opsForSet().add(HotnessKeys.HOT_EVENTS, eventId))) {
                    redisTemplate.opsForValue().set(HotnessKeys.hotFlag(eventId), "1", flagTtl);
                    publisher.publishTransition(eventId, true, rate);
                    promoted++;
                }
            } else if (wasHot && rate <= props.getExitThreshold()) {
                if (changed(redisTemplate.opsForSet().remove(HotnessKeys.HOT_EVENTS, eventId))) {
                    redisTemplate.delete(HotnessKeys.hotFlag(eventId));
                    publisher.publishTransition(eventId, false, rate);
                    demoted++;
                }
            } else if (wasHot) {
                redisTemplate.opsForValue().set(HotnessKeys.hotFlag(eventId), "1", flagTtl);
            }
        }

        if (promoted > 0 || demoted > 0) {
            log.info("HotnessWatchdog tick: {} events evaluated, {} promoted, {} demoted",
                    candidates.size(), promoted, demoted);
        }
    }

    /** Views in the last complete window, scaled to one minute. */
    private Map<String, Long> viewsPerMinute(Collection<String> eventIds, long second) {
        int  bucketSeconds = props.getBucketSeconds();
        int  buckets       = props.getWindowSeconds() / bucketSeconds;
        long current       = HotnessKeys.bucketOf(second, bucketSeconds);

        List<String> ids  = new ArrayList<>(eventIds);
        List<String> keys = new ArrayList<>(ids.size() * buckets);
        for (String id : ids) {
            for (long b = current - buckets; b < current; b++) {
                keys.add(HotnessKeys.viewCount(id, b));
            }
        }

        List<String> values = new ArrayList<>(keys.size());
        for (int from = 0; from < keys.size(); from += MGET_BATCH) {
            List<String> part = redisTemplate.opsForValue()
                    .multiGet(keys.subList(from, Math.min(from + MGET_BATCH, keys.size())));
            if (part == null) {
                throw new IllegalStateException("Redis MGET returned no reply");
            }
            values.addAll(part);
        }

        Map<String, Long> rates = new HashMap<>();
        for (int i = 0; i < ids.size(); i++) {
            long views = 0;
            for (int j = 0; j < buckets; j++) {
                views += parseCount(values.get(i * buckets + j));
            }
            rates.put(ids.get(i), views * 60 / props.getWindowSeconds());
        }
        return rates;
    }

    private static long parseCount(String value) {
        if (value == null) return 0;   // no view in that bucket
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            log.warn("HotnessWatchdog: non-numeric view count: {}", value);
            return 0;
        }
    }

    /** SADD / SREM reply: 1 means this call changed the set. */
    private static boolean changed(Long reply) {
        return reply != null && reply == 1L;
    }
}
