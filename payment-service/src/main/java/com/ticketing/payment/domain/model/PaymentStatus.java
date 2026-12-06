package com.ticketing.payment.domain.model;

public enum PaymentStatus {
    /** Charge command received; gateway call not yet returned. */
    PENDING,

    /**
     * A {@link com.ticketing.common.events.PaymentCancelCommand} arrived before the
     * payment finished. If a gateway call is in flight and succeeds, the payment
     * service calls {@code gateway.refund()} and moves to {@link #REFUNDED}; if it
     * fails, or no call was in flight, the payment ends {@link #FAILED} with no charge.
     */
    CANCELLATION_REQUESTED,

    /** Gateway returned success; money has moved. */
    SUCCESS,

    /** Gateway returned success but was subsequently refunded. */
    REFUNDED,

    /** No charge was made: retries exhausted, charge deadline passed, or cancelled first. */
    FAILED
}
