package com.ticketing.common.cache;

import com.github.benmanes.caffeine.cache.Expiry;

import java.time.Duration;

/**
 * A Caffeine expiry that gives each entry its own lifetime, drawn from
 * {@code base ± spread} (see {@link Jitter}). Used in place of
 * {@code expireAfterWrite(base)}:
 *
 * <pre>
 *   Caffeine.newBuilder().expireAfter(new JitteredExpiry(Duration.ofSeconds(30), 0.10))
 * </pre>
 *
 * <ul>
 *   <li><b>Created</b>: a fresh random lifetime.
 *   <li><b>Updated</b> (put, or a refresh landed): a fresh random lifetime,
 *       since a new value starts a new life.
 *   <li><b>Read</b>: the remaining lifetime is kept as it is. Extending it here
 *       would turn this into sliding expiry: an entry read often would never
 *       expire, and nothing would bound how stale it gets.
 * </ul>
 *
 * Caffeine does not allow {@code expireAfterWrite} next to a variable expiry,
 * so this class is the only lifetime limit. It does combine with
 * {@code refreshAfterWrite}.
 */
public final class JitteredExpiry implements Expiry<Object, Object> {

    private final long   baseNanos;
    private final double spread;

    public JitteredExpiry(Duration base, double spread) {
        if (base.isZero() || base.isNegative()) {
            throw new IllegalArgumentException("base must be positive, was " + base);
        }
        Jitter.checkSpread(spread);
        this.baseNanos = base.toNanos();
        this.spread    = spread;
    }

    /** {@code base} with the default ±10 % spread. */
    public static JitteredExpiry of(Duration base) {
        return new JitteredExpiry(base, Jitter.DEFAULT_SPREAD);
    }

    /** The shortest lifetime any entry can get. A refresh mark must come before it. */
    public Duration shortest() {
        return Duration.ofNanos(Math.round(baseNanos * (1 - spread)));
    }

    /** The longest lifetime any entry can get: how stale a served value can be. */
    public Duration longest() {
        return Duration.ofNanos(Math.round(baseNanos * (1 + spread)));
    }

    @Override
    public long expireAfterCreate(Object key, Object value, long currentTime) {
        return Jitter.aroundNanos(baseNanos, spread);
    }

    @Override
    public long expireAfterUpdate(Object key, Object value, long currentTime, long currentDuration) {
        return Jitter.aroundNanos(baseNanos, spread);
    }

    @Override
    public long expireAfterRead(Object key, Object value, long currentTime, long currentDuration) {
        return currentDuration;
    }
}
