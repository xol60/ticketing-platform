package com.ticketing.ticket.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Timings of ticket-service's caches. See {@link CacheConfig} (L1) and
 * {@link com.ticketing.ticket.cache.TicketL2Cache} (L2).
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "ticket-cache")
public class TicketCacheProperties {

    /**
     * Every lifetime below is drawn from {@code ttl × (1 ± jitter)}, so entries
     * written together do not all expire together. 0 turns it off.
     */
    @DecimalMin("0.0")
    @DecimalMax("0.5")
    private double jitter = 0.10;

    @Valid
    private L1 l1 = new L1();

    @Valid
    private L2 l2 = new L2();

    /**
     * The refresh mark must come before the shortest possible lifetime, or some
     * entries would expire before anyone could refresh them.
     */
    @AssertTrue(message = "ticket-cache.l1.refresh-seconds must be below the shortest L1 lifetime, "
            + "ttl-seconds × (1 − jitter)")
    public boolean isL1RefreshBeforeShortestLifetime() {
        return l1.refreshSeconds < l1.ttlSeconds * (1 - jitter);
    }

    /** The in-process Caffeine caches: tickets, tickets-event, event-multiplier. */
    @Getter
    @Setter
    public static class L1 {

        /** Lifetime before jitter. No entry is served past {@code ttl × (1 + jitter)}. */
        @Positive
        private int ttlSeconds = 30;

        /**
         * After this age, the next read still gets the cached value at once,
         * and starts one background reload of that entry.
         */
        @Positive
        private int refreshSeconds = 20;

        /** Threads that run background reloads. Also caps how many run at once. */
        @Positive
        private int refreshThreads = 2;

        public Duration ttl() {
            return Duration.ofSeconds(ttlSeconds);
        }

        public Duration refresh() {
            return Duration.ofSeconds(refreshSeconds);
        }
    }

    /** The Redis cache shared by all pods: ticket:cache:*. */
    @Getter
    @Setter
    public static class L2 {

        /** Lifetime before jitter. */
        @Positive
        private int ttlSeconds = 30;

        public Duration ttl() {
            return Duration.ofSeconds(ttlSeconds);
        }
    }
}
