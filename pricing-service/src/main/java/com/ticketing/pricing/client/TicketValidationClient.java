package com.ticketing.pricing.client;

import com.ticketing.common.http.Downstream;
import com.ticketing.pricing.config.CacheConfig;
import com.ticketing.pricing.config.ClientProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import java.math.BigDecimal;
import java.util.Map;


/**
 * Validates that an event exists in ticket-service before a price rule is created.
 * Fail-closed: if the event doesn't exist or the call fails, throws an exception.
 * An open circuit fails closed the same way, only sooner.
 * A 404 is an answer, not an outage, and does not count against the circuit.
 */
@Slf4j
@Component
public class TicketValidationClient {

    private final Downstream ticketService;

    public TicketValidationClient(ClientProperties properties,
                                  CircuitBreakerRegistry circuitBreakers) {
        ClientProperties.TicketService config = properties.getTicketService();
        this.ticketService = new Downstream("ticket-service", config.getUrl(),
                config.getConnectTimeoutMs(), config.getReadTimeoutMs(),
                circuitBreakers);
    }

    /**
     * Validates the event exists. Throws if not found or unreachable.
     *
     * @throws IllegalArgumentException if event does not exist (404)
     * @throws IllegalStateException    if ticket-service is unreachable
     */
    public void validateEventExists(String eventId) {
        try {
            ticketService.call(rc -> rc.get()
                    .uri("/internal/events/{eventId}/status", eventId)
                    .retrieve()
                    .toBodilessEntity());
            log.debug("Event {} confirmed to exist in ticket-service", eventId);
        } catch (HttpClientErrorException.NotFound e) {
            throw new IllegalArgumentException("Event not found: " + eventId);
        } catch (Exception e) {
            log.error("ticket-service unreachable when validating eventId={}: {}", eventId, e.getMessage());
            throw new IllegalStateException("Cannot validate event — ticket-service unavailable");
        }
    }

    /**
     * Fetches ticket summary (facePrice + eventId) from ticket-service.
     * Cached in Caffeine for 10 minutes — facePrice and eventId rarely change.
     */
    // sync=true: stampede protection — concurrent saga lock-price calls for the
    // same ticketId after cache expiry would otherwise all hit ticket-service
    // simultaneously. Per-JVM Spring Cache coalesces them to one HTTP call.
    @Cacheable(value = CacheConfig.FACE_PRICE_CACHE, key = "#ticketId", sync = true)
    public TicketSummary getTicketSummary(String ticketId) {
        try {
            TicketResponse response = ticketService.call(rc -> rc.get()
                    .uri("/api/tickets/{ticketId}", ticketId)
                    .retrieve()
                    .body(TicketResponse.class));
            TicketSummary summary = response != null ? response.data() : null;
            if (summary == null || summary.getFacePrice() == null) {
                throw new IllegalStateException("Invalid response from ticket-service for ticketId=" + ticketId);
            }
            log.debug("Fetched ticketSummary facePrice={} eventId={} for ticketId={}",
                    summary.getFacePrice(), summary.getEventId(), ticketId);
            return summary;
        } catch (HttpClientErrorException.NotFound e) {
            throw new IllegalArgumentException("Ticket not found: " + ticketId);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("ticket-service unreachable when fetching ticket ticketId={}: {}", ticketId, e.getMessage());
            throw new IllegalStateException("Cannot fetch ticket — ticket-service unavailable");
        }
    }

    public BigDecimal getFacePrice(String ticketId) {
        return getTicketSummary(ticketId).getFacePrice();
    }

    public String getEventId(String ticketId) {
        return getTicketSummary(ticketId).getEventId();
    }

    /**
     * Resolves the owner (auth-service user id) of an event, for EVENT_OWNER
     * ownership checks on price-rule writes. Returns {@code null} if the event
     * has no owner or ticket-service is unreachable — callers treat that as
     * "cannot confirm ownership" and fail closed for non-admins.
     */
    public String getEventOwnerId(String eventId) {
        try {
            EventOwnerView view = ticketService.call(rc -> rc.get()
                    .uri("/internal/events/{eventId}/status", eventId)
                    .retrieve()
                    .body(EventOwnerView.class));
            return view != null ? view.ownerId() : null;
        } catch (HttpClientErrorException.NotFound e) {
            throw new IllegalArgumentException("Event not found: " + eventId);
        } catch (Exception e) {
            log.error("ticket-service unreachable when resolving owner for eventId={}: {}",
                    eventId, e.getMessage());
            throw new IllegalStateException("Cannot resolve event owner — ticket-service unavailable");
        }
    }

    /**
     * Sold tickets per event (RESERVED + CONFIRMED), counted by ticket-service
     * from its own table. Events with none sold are absent from the map.
     *
     * @throws IllegalStateException if ticket-service cannot answer. Callers must
     *         not read that as "nothing sold": it would drop every surge to 1.0.
     */
    public Map<String, Long> getSoldTicketCounts() {
        Map<String, Long> counts;
        try {
            counts = ticketService.call(rc -> rc.get()
                    .uri("/internal/events/sold-ticket-counts")
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Long>>() { }));
        } catch (Exception e) {
            log.error("ticket-service unreachable when fetching sold ticket counts: {}", e.getMessage());
            throw new IllegalStateException("Cannot fetch sold ticket counts — ticket-service unavailable");
        }
        if (counts == null) {
            throw new IllegalStateException("Empty response from ticket-service for sold ticket counts");
        }
        return counts;
    }

    /** Public endpoints of ticket-service wrap their payload: {@code {"success":…,"data":{…}}}. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record TicketResponse(TicketSummary data) { }

    /** Minimal projection of the event-status payload — only the owner matters here. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record EventOwnerView(String ownerId) { }
}
