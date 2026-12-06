package com.ticketing.common.events;

import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;

@Getter @Setter @NoArgsConstructor
public class PaymentChargeCommand extends DomainEvent {
    private String     orderId;
    private String     userId;
    private String     ticketId;
    private BigDecimal amount;
    /**
     * The ticket's hold ends here (TicketReservedEvent.reservedUntil). payment-service
     * starts no charge attempt after it, so nobody pays for a ticket already let go.
     * Null means no deadline (commands from before this field existed).
     */
    private Instant    chargeDeadline;

    public PaymentChargeCommand(String traceId, String sagaId,
                                String orderId, String userId,
                                String ticketId, BigDecimal amount,
                                Instant chargeDeadline) {
        super(traceId, sagaId);
        this.orderId        = orderId;
        this.userId         = userId;
        this.ticketId       = ticketId;
        this.amount         = amount;
        this.chargeDeadline = chargeDeadline;
    }
}
