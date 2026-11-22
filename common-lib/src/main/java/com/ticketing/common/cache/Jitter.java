package com.ticketing.common.cache;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Random spread around a cache lifetime.
 *
 * <p>Entries written together expire together. With a fixed TTL a hot entry is
 * reloaded the moment it expires, so a group loaded at the same moment (after a
 * restart, a Redis flush, a mass eviction) keeps expiring at the same moment,
 * cycle after cycle, and each time sends its loads to the database at once.
 * Drawing every lifetime from {@code base ± spread} breaks that group up on the
 * first cycle: with ±10 % of 30 s, entries loaded within 2 s expire over 8 s.
 *
 * <p>The spread is symmetric, so the average lifetime stays {@code base}; the
 * longest is {@code base × (1 + spread)}, which is the new staleness bound.
 */
public final class Jitter {

    /** Spread used where a service does not configure its own: ±10 %. */
    public static final double DEFAULT_SPREAD = 0.10;

    private Jitter() {}

    /** A lifetime drawn uniformly from {@code [base × (1 − spread), base × (1 + spread)]}. */
    public static Duration around(Duration base, double spread) {
        return Duration.ofNanos(aroundNanos(base.toNanos(), spread));
    }

    static long aroundNanos(long baseNanos, double spread) {
        checkSpread(spread);
        if (spread == 0) {
            return baseNanos;
        }
        double factor = 1 + ThreadLocalRandom.current().nextDouble(-spread, spread);
        return Math.max(1, Math.round(baseNanos * factor));
    }

    static void checkSpread(double spread) {
        if (spread < 0 || spread >= 1) {
            throw new IllegalArgumentException("spread must be in [0, 1), was " + spread);
        }
    }
}
