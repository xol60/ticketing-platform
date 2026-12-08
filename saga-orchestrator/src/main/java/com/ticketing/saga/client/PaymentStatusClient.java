package com.ticketing.saga.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.ticketing.common.http.Downstream;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Asks payment-service how an order's payment stands
 * ({@code GET /internal/payments/{orderId}}), for sagas that heard nothing back
 * (SagaOrchestrator#reconcilePayments).
 *
 * <p>Anything but a payment record (404, an error, a timeout, an open circuit)
 * comes back empty, meaning "not known yet": the caller asks again on its next
 * tick. Nothing here decides what a payment status means for the saga.
 */
@Component
public class PaymentStatusClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentStatusClient.class);

    /** The fields of payment-service's PaymentResponse the saga uses. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PaymentView(String status, String paymentReference, String failureReason,
                              int attemptCount, BigDecimal amount) {}

    private final Downstream paymentService;

    public PaymentStatusClient(@Value("${clients.payment-service.url}") String url,
                               @Value("${clients.payment-service.connect-timeout-ms:300}") int connectTimeoutMs,
                               @Value("${clients.payment-service.read-timeout-ms:1000}") int readTimeoutMs,
                               CircuitBreakerRegistry circuitBreakers) {
        this.paymentService = new Downstream("payment-service", url,
                connectTimeoutMs, readTimeoutMs, circuitBreakers);
    }

    public Optional<PaymentView> find(String orderId) {
        try {
            return Optional.ofNullable(paymentService.call(rc -> rc.get()
                    .uri("/internal/payments/{orderId}", orderId)
                    .retrieve()
                    .body(PaymentView.class)));
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();   // payment-service has no payment for this order
        } catch (Exception e) {
            log.warn("Payment lookup failed for orderId={}: {}", orderId, e.toString());
            return Optional.empty();
        }
    }
}
