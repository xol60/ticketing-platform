package com.ticketing.payment.service;

import java.util.Optional;

/**
 * The payment provider (Stripe, Braintree, ...), as {@link PaymentService} needs it.
 *
 * <p>We cannot commit to our database and to the provider at the same time, so
 * any call can end with money moved and nothing written down. What makes that
 * repairable is the provider's own memory: a charge has a number of its own,
 * (order, attempt), which goes along as the idempotency key. Asking again under
 * the same number returns the first answer instead of charging again.
 */
public interface ExternalPaymentGateway {

    /**
     * Charges the buyer, or returns the first answer if this (order, attempt)
     * was asked before.
     *
     * @param attempt 1-based; a new attempt is a new charge
     * @return charged or declined: either way, the provider has decided
     * @throws PaymentGatewayException no answer, so the charge may have been made or not
     */
    PaymentResult charge(String orderId, int attempt);

    /**
     * What became of a charge, without making one.
     *
     * @return empty when the provider never received it, so no money moved
     * @throws PaymentGatewayException no answer: still not known
     */
    Optional<PaymentResult> find(String orderId, int attempt);

    /**
     * Gives a charge back. Safe to repeat: one reference is refunded once.
     *
     * @param reference the {@code paymentReference} the charge returned
     * @throws PaymentGatewayException no answer, or refused: the money may still be held
     */
    void refund(String orderId, String reference);

    /** @param reference set when charged; {@code failureReason} set when declined */
    record PaymentResult(boolean success, String reference, String failureReason) {

        public static PaymentResult charged(String reference) {
            return new PaymentResult(true, reference, null);
        }

        public static PaymentResult declined(String reason) {
            return new PaymentResult(false, null, reason);
        }
    }

    /** The provider gave no usable answer. A declined card is an answer, not this. */
    class PaymentGatewayException extends RuntimeException {
        public PaymentGatewayException(String message) {
            super(message);
        }

        public PaymentGatewayException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
