package com.ticketing.pricing.service;

import com.ticketing.pricing.client.TicketValidationClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Every 30 s: ask ticket-service how many tickets each event has sold, then let
 * {@link PricingService#recalculatePrices(Map)} turn that into surge multipliers.
 *
 * <p>A separate bean on purpose. The HTTP call must run before the database
 * transaction opens, so no connection is held while waiting on the network.
 * Inside PricingService that would take a call from one of its own methods to
 * another, and such a call skips the Spring proxy, so its
 * {@code @Transactional} would be ignored. Calling across beans goes through
 * the proxy.
 *
 * <p>If ticket-service cannot answer, the cycle is skipped and every rule
 * keeps its current figures. Treating the failure as "nothing sold" would drop
 * every surge to 1.0 because of an outage.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PriceRecalculationJob {

    private final TicketValidationClient ticketService;
    private final PricingService         pricingService;

    @Scheduled(fixedDelay = 30_000)
    public void run() {
        Map<String, Long> soldByEvent;
        try {
            soldByEvent = ticketService.getSoldTicketCounts();
        } catch (IllegalStateException e) {
            log.warn("Price recalculation skipped, current surges kept: {}", e.getMessage());
            return;
        }
        pricingService.recalculatePrices(soldByEvent);
    }
}
