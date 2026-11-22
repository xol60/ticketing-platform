package com.ticketing.order.client;

import com.ticketing.common.http.Downstream;
import com.ticketing.order.config.ClientProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Anti-Corruption Layer: HTTP client that calls ticket-service to verify
 * whether the event associated with a ticket is currently open for sales.
 *
 * Behaviour:
 *  - Returns false if ticket-service explicitly says the event is closed.
 *  - Returns true (fail-open) if ticket-service is unreachable, times out, or errors —
 *    because the saga orchestrator will perform its own guard check once the
 *    reserve command reaches ticket-service.
 *  - An open circuit lands in the same fail-open branch, but without waiting
 *    for a timeout first.
 */
@Slf4j
@Component
public class EventValidationClient {

    private final Downstream ticketService;

    public EventValidationClient(ClientProperties properties,
                                 CircuitBreakerRegistry circuitBreakers) {
        ClientProperties.TicketService config = properties.getTicketService();
        this.ticketService = new Downstream("ticket-service", config.getUrl(),
                config.getConnectTimeoutMs(), config.getReadTimeoutMs(),
                circuitBreakers);
    }

    /**
     * @param ticketId the ticket being ordered
     * @return true if the event is open for sales, false if explicitly closed
     */
    public boolean isEventOpenForSales(String ticketId) {
        try {
            EventSummary summary = ticketService.call(rc -> rc.get()
                    .uri("/internal/tickets/{ticketId}/event-status", ticketId)
                    .retrieve()
                    .body(EventSummary.class));
            if (summary == null) {
                log.warn("Null response from ticket-service for ticketId={}, failing open", ticketId);
                return true;
            }
            return summary.isOpenForSales();
        } catch (Exception e) {
            log.warn("Event validation unavailable for ticketId={}, failing open: {}", ticketId, e.getMessage());
            return true; // fail-open — saga guard is the final authority
        }
    }
}
