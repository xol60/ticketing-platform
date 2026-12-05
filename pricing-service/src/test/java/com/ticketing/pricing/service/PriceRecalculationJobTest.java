package com.ticketing.pricing.service;

import com.ticketing.pricing.client.TicketValidationClient;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What the 30-second job does with ticket-service's answer, or with its absence. */
class PriceRecalculationJobTest {

    private final TicketValidationClient ticketService  = mock(TicketValidationClient.class);
    private final PricingService         pricingService = mock(PricingService.class);
    private final PriceRecalculationJob  job = new PriceRecalculationJob(ticketService, pricingService);

    @Test
    void theCountsFromTicketServiceAreRecalculatedFrom() {
        Map<String, Long> sold = Map.of("event-1", 12L);
        when(ticketService.getSoldTicketCounts()).thenReturn(sold);

        job.run();

        verify(pricingService).recalculatePrices(sold);
    }

    /** An outage is not "nothing sold": recalculating from it would drop every surge to 1.0. */
    @Test
    void whenTicketServiceCannotAnswerTheCycleIsSkipped() {
        when(ticketService.getSoldTicketCounts())
                .thenThrow(new IllegalStateException("ticket-service unavailable"));

        job.run();

        verify(pricingService, never()).recalculatePrices(any());
    }
}
