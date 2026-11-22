package com.ticketing.ticket.watchdog;

import com.ticketing.ticket.config.HotnessProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Counts views of an event's ticket list, with one Redis counter per time
 * bucket: {@code event-views:{eventId}:{bucket}}, 10 s per bucket by default.
 *
 * <p>The watchdog adds up the last {@code windowSeconds / bucketSeconds}
 * complete buckets, which is the number of views in the last minute.
 *
 * <p>A single counter whose TTL is pushed forward on every hit cannot measure
 * that. It only resets after a full minute without views, so steady light
 * traffic keeps adding to it. One view every 30 s would reach 50 after 25
 * minutes and be reported as 50 views per minute.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EventViewCounter {

    private final StringRedisTemplate redisTemplate;
    private final HotnessProperties   props;

    /**
     * Records one view now. Never throws: a Redis failure costs hot detection,
     * not the page load.
     */
    public void record(String eventId) {
        record(eventId, Instant.now());
    }

    void record(String eventId, Instant now) {
        try {
            long second = now.getEpochSecond();
            long bucket = HotnessKeys.bucketOf(second, props.getBucketSeconds());
            String key  = HotnessKeys.viewCount(eventId, bucket);

            Long count = redisTemplate.opsForValue().increment(key);
            // The key name already ties the count to one 10 s slice, so pushing
            // the TTL forward on each hit cannot stretch it over more time. The
            // TTL only removes the key once the watchdog has stopped reading it:
            // the last read is one bucket after the window, plus one bucket of
            // margin for clock differences between pods.
            redisTemplate.expire(key, Duration.ofSeconds(
                    props.getWindowSeconds() + 2L * props.getBucketSeconds()));

            if (count != null && count == 1L) {
                // First view of this event in this bucket: register it for the
                // watchdog. Once per event per bucket, not once per view.
                redisTemplate.opsForZSet().add(HotnessKeys.VIEWED_EVENTS, eventId, second);
            }
        } catch (Exception e) {
            log.debug("View counter failed for eventId={}: {}", eventId, e.getMessage());
        }
    }
}
