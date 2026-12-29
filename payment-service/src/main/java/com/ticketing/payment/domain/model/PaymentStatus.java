package com.ticketing.payment.domain.model;

public enum PaymentStatus {
    /** Charge command received; gateway call not yet returned. */
    PENDING,

    /**
     * A {@link com.ticketing.common.events.PaymentCancelCommand} arrived before the
     * payment finished. If a charge went through after all, the payment moves to
     * {@link #REFUND_REQUESTED}; if not, it ends {@link #FAILED} with no charge.
     */
    CANCELLATION_REQUESTED,

    /**
     * The buyer was charged and must get the money back, but the gateway has not
     * confirmed the refund yet. The watchdog keeps asking until it does.
     */
    REFUND_REQUESTED,

    /** Gateway returned success; money has moved. */
    SUCCESS,

    /** The gateway confirmed the refund: the buyer has the money back. */
    REFUNDED,

    /** No charge was made: retries exhausted, charge deadline passed, or cancelled first. */
    FAILED
}
