package com.ticketing.common.events;

import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;

@Getter @Setter @NoArgsConstructor
public class TicketReservedEvent extends DomainEvent {
    private String ticketId;
    private String orderId;
    private String userId;
    private String eventId;
    private BigDecimal lockedPrice;
    /**
     * When the ticket's hold ends. The saga hands it to payment-service as the
     * charge deadline: no charge may start after it. Null from older producers.
     */
    private Instant reservedUntil;

    public TicketReservedEvent(String traceId, String sagaId,
                               String ticketId, String orderId,
                               String userId, String eventId, BigDecimal lockedPrice) {
        this(traceId, sagaId, ticketId, orderId, userId, eventId, lockedPrice, null);
    }

    public TicketReservedEvent(String traceId, String sagaId,
                               String ticketId, String orderId,
                               String userId, String eventId, BigDecimal lockedPrice,
                               Instant reservedUntil) {
        super(traceId, sagaId);
        this.ticketId      = ticketId;
        this.orderId       = orderId;
        this.userId        = userId;
        this.eventId       = eventId;
        this.lockedPrice   = lockedPrice;
        this.reservedUntil = reservedUntil;
    }
}
