package com.ticketing.common.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 1 000 entries written at the same instant, base 30 s, spread ±10 % → lifetimes in [27 s, 33 s]. */
class JitteredExpiryTest {

    static final int N = 1_000;

    final AtomicLong nanos = new AtomicLong();
    final Ticker ticker = nanos::get;

    Cache<Object, Object> cacheWith(JitteredExpiry expiry) {
        Cache<Object, Object> cache = Caffeine.newBuilder().expireAfter(expiry).ticker(ticker).build();
        IntStream.range(0, N).forEach(i -> cache.put(i, "v"));
        return cache;
    }

    long alive(Cache<Object, Object> cache) {
        return IntStream.range(0, N).filter(i -> cache.getIfPresent(i) != null).count();
    }

    void at(double seconds) {
        nanos.set(Math.round(seconds * 1e9));
    }

    @Test
    void entriesWrittenTogetherExpireSpreadOverTheWholeRange() {
        Cache<Object, Object> cache = cacheWith(new JitteredExpiry(Duration.ofSeconds(30), 0.10));

        at(26.9);
        assertThat(alive(cache)).isEqualTo(N);                    // none before 27 s
        at(28.5);
        assertThat(alive(cache)).isBetween(600L, 900L);           // ~75 % left
        at(30.0);
        assertThat(alive(cache)).isBetween(400L, 600L);           // ~half
        at(31.5);
        assertThat(alive(cache)).isBetween(100L, 400L);           // ~25 % left
        at(33.1);
        assertThat(alive(cache)).isZero();                        // none after 33 s
    }

    @Test
    void readingDoesNotExtendTheLifetime() {
        Cache<Object, Object> cache = cacheWith(new JitteredExpiry(Duration.ofSeconds(30), 0.10));

        for (double t = 1; t <= 26; t += 1) {                    // every entry read once a second
            at(t);
            alive(cache);
        }
        at(33.1);
        assertThat(alive(cache)).isZero();
    }

    @Test
    void anUpdateDrawsANewLifetimeFromTheUpdate() {
        Cache<Object, Object> cache = cacheWith(new JitteredExpiry(Duration.ofSeconds(30), 0.10));

        at(20);
        IntStream.range(0, N).forEach(i -> cache.put(i, "v2"));   // e.g. a refresh landed

        at(46.9);                                                  // 20 + 26.9
        assertThat(alive(cache)).isEqualTo(N);
        at(53.1);                                                  // 20 + 33.1
        assertThat(alive(cache)).isZero();
    }

    @Test
    void zeroSpreadIsAFixedLifetime() {
        Cache<Object, Object> cache = cacheWith(new JitteredExpiry(Duration.ofSeconds(30), 0));

        at(29.999);
        assertThat(alive(cache)).isEqualTo(N);
        at(30.001);
        assertThat(alive(cache)).isZero();
    }

    @Test
    void boundsAreReported() {
        JitteredExpiry expiry = new JitteredExpiry(Duration.ofSeconds(30), 0.10);
        assertThat(expiry.shortest()).isEqualTo(Duration.ofSeconds(27));
        assertThat(expiry.longest()).isEqualTo(Duration.ofSeconds(33));
    }

    @Test
    void redisStyleLifetimesStayInRange() {
        for (int i = 0; i < 10_000; i++) {
            assertThat(Jitter.around(Duration.ofSeconds(30), 0.10))
                    .isBetween(Duration.ofSeconds(27), Duration.ofSeconds(33));
        }
    }

    @Test
    void spreadMustBeBelowOne() {
        assertThatThrownBy(() -> new JitteredExpiry(Duration.ofSeconds(30), 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Jitter.around(Duration.ofSeconds(30), -0.1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
