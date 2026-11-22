package com.ticketing.ticket.watchdog;

/**
 * Redis key layout shared by {@link EventViewCounter}, which writes, and
 * {@link EventHotnessWatchdog}, which reads. Kept in one place so the two
 * sides cannot drift apart.
 *
 * <ul>
 *   <li>{@code event-views:{eventId}:{bucket}}: STRING counter of the views
 *       in one time bucket, where {@code bucket = epochSecond / bucketSeconds}.
 *   <li>{@code hotness:viewed-events}: ZSET of recently viewed event ids,
 *       scored by the epoch second they were registered. The watchdog finds
 *       its candidates here instead of SCANning the whole keyspace.
 *   <li>{@code hotness:hot-events}: SET of the event ids currently HOT. It is
 *       the watchdog's own record, and SADD/SREM on it decide which pod
 *       publishes a transition.
 *   <li>{@code event-hot:{eventId}}: flag with a TTL, for readers.
 * </ul>
 */
final class HotnessKeys {

    static final String VIEWED_EVENTS = "hotness:viewed-events";
    static final String HOT_EVENTS    = "hotness:hot-events";

    private HotnessKeys() {}

    static long bucketOf(long epochSecond, int bucketSeconds) {
        return epochSecond / bucketSeconds;
    }

    static String viewCount(String eventId, long bucket) {
        return "event-views:" + eventId + ":" + bucket;
    }

    static String hotFlag(String eventId) {
        return "event-hot:" + eventId;
    }
}
