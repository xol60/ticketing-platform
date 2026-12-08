package com.ticketing.payment.controller;

import com.ticketing.payment.dto.response.PaymentResponse;
import com.ticketing.payment.exception.PaymentNotFoundException;
import com.ticketing.payment.service.PaymentService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * For other services inside the Docker network. nginx forwards only /api/ to
 * the gateway, so these paths are not reachable from outside and carry no
 * auth headers: callers are trusted by the network boundary, as with
 * reservation-service's /internal endpoints.
 */
@RestController
@RequestMapping("/internal/payments")
@RequiredArgsConstructor
public class InternalPaymentController {

    private final PaymentService paymentService;

    /**
     * The payment of an order, for saga-orchestrator's sagas that heard nothing
     * back from payment (SagaOrchestrator#reconcilePayments). The body is the
     * plain {@link PaymentResponse}, not wrapped in ApiResponse.
     *
     * @return 404 when payment-service never received the charge command
     */
    @GetMapping("/{orderId}")
    public ResponseEntity<PaymentResponse> getPayment(@PathVariable String orderId) {
        try {
            return ResponseEntity.ok(paymentService.getPaymentByOrderId(orderId));
        } catch (PaymentNotFoundException e) {
            return ResponseEntity.notFound().build();
        }
    }
}
