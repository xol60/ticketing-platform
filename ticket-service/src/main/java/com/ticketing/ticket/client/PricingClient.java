package com.ticketing.ticket.client;

import com.ticketing.common.http.Downstream;
import com.ticketing.ticket.config.ClientProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Calls pricing-service to fetch the current surge multiplier for an event.
 *
 * <h3>Why this exists</h3>
 * The "list available tickets for an event" endpoint shows the effective price of
 * each ticket = {@code facePrice × surgeMultiplier}. The multiplier is event-scoped,
 * not ticket-scoped — so we batch by fetching ONCE per event per page render and
 * multiply locally for every ticket. This collapses what would have been an
 * N-call fan-out (one per ticket) into a single call per page.
 *
 * <h3>Caching</h3>
 * Results are cached in Caffeine under {@code event-multiplier} for 30 seconds
 * — matching pricing-service's own recalculation cadence. So even under heavy
 * browse traffic (10k concurrent users on one event), pricing-service receives
 * at most one call per event every 30 seconds.
 *
 * <h3>Failure mode</h3>
 * If pricing-service is unreachable the client returns {@link Optional#empty()}
 * and the caller falls back to face price (effectivePrice == facePrice).
 * Worse search UX than showing the surge price, but never worse than refusing
 * to serve the page.
 *
 * <p>The cache sits outside the circuit breaker ({@code @Cacheable} wraps the
 * method, the breaker wraps only the HTTP exchange inside it), so a cached
 * multiplier keeps being served while the circuit is open.
 */
@Slf4j
@Component
public class PricingClient {

    private final Downstream pricingService;

    public PricingClient(ClientProperties properties,
                         CircuitBreakerRegistry circuitBreakers) {
        ClientProperties.PricingService config = properties.getPricingService();
        this.pricingService = new Downstream("pricing-service", config.getUrl(),
                config.getConnectTimeoutMs(), config.getReadTimeoutMs(),
                circuitBreakers);
    }

    /**
     * Fetches the current surge multiplier for {@code eventId}.
     * The 30-second Caffeine cache means callers can invoke this freely per
     * page render without hammering pricing-service.
     *
     * @return the multiplier (e.g. {@code 1.5} for a 1.5× surge), or empty if
     *         the rule could not be fetched. Callers should default to
     *         {@link BigDecimal#ONE} (face price) on empty.
     */
    // Spring Cache automatically unwraps Optional return values:
    //   • Optional.of(x)   → cached as x (the BigDecimal)
    //   • Optional.empty() → not cached at all (no put fires)
    // So the negative-caching guard we'd otherwise need is built into Spring.
    // sync=true adds stampede protection: when many orders for the same event
    // race on a cold cache, only one actually fetches from pricing-service.
    // (Note: Spring's @Cacheable forbids combining sync=true with `unless`,
    // but the Optional auto-skip behaviour makes `unless` redundant anyway.)
    @Cacheable(value = "event-multiplier", key = "#eventId", sync = true)
    public Optional<BigDecimal> getCurrentMultiplier(String eventId) {
        try {
            return Optional.of(fetchMultiplier(eventId));
        } catch (Exception e) {
            log.warn("pricing-service unreachable for eventId={}: {}", eventId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * One uncached call to pricing-service. Throws on any failure, including an
     * answer without a multiplier.
     *
     * <p>Also the background refresh of the {@code event-multiplier} entry (see
     * CacheConfig). It must call this method, not the cached one: the cached
     * one would just return the entry being refreshed. Throwing, instead of
     * returning empty, tells the cache to keep the multiplier it already has.
     */
    public BigDecimal fetchMultiplier(String eventId) {
        PriceRuleSummary summary = pricingService.call(rc -> rc.get()
                .uri("/api/pricing/rules/{eventId}", eventId)
                .retrieve()
                .body(PriceRuleSummary.class));
        if (summary == null || summary.getSurgeMultiplier() == null) {
            throw new IllegalStateException("pricing-service returned no multiplier for eventId=" + eventId);
        }
        return summary.getSurgeMultiplier();
    }
}
