package com.ticketing.payment.controller;

import com.ticketing.common.dto.ApiResponse;
import com.ticketing.payment.dto.response.PaymentResponse;
import com.ticketing.payment.exception.PaymentNotFoundException;
import com.ticketing.payment.service.PaymentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payments")
@RequiredArgsConstructor
@Slf4j
public class PaymentController {

    private final PaymentService paymentService;

    /**
     * GET /api/payments/{orderId}
     * Returns full payment record for the given order, if it is the caller's.
     */
    @GetMapping("/{orderId}")
    public ResponseEntity<ApiResponse<PaymentResponse>> getPayment(
            @PathVariable String orderId,
            @RequestHeader("X-User-Id") String userId) {
        log.debug("[PaymentController] GET /api/payments/{}", orderId);
        PaymentResponse response = ownPayment(orderId, userId);
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    /**
     * GET /api/payments/{orderId}/status
     * Returns only the payment status string, if the order is the caller's.
     */
    @GetMapping("/{orderId}/status")
    public ResponseEntity<ApiResponse<String>> getPaymentStatus(
            @PathVariable String orderId,
            @RequestHeader("X-User-Id") String userId) {
        log.debug("[PaymentController] GET /api/payments/{}/status", orderId);
        PaymentResponse response = ownPayment(orderId, userId);
        return ResponseEntity.ok(ApiResponse.ok(response.getStatus().name()));
    }

    /**
     * Someone else's payment gets the same 404 as one that does not exist, so the
     * answer does not reveal which order ids are real.
     *
     * <p>The check is here and not in {@link PaymentService#getPaymentByOrderId}:
     * saga-orchestrator reads payments through that method too, for no user.
     */
    private PaymentResponse ownPayment(String orderId, String userId) {
        PaymentResponse payment = paymentService.getPaymentByOrderId(orderId);
        if (!userId.equals(payment.getUserId())) {
            throw new PaymentNotFoundException(orderId);
        }
        return payment;
    }
}
