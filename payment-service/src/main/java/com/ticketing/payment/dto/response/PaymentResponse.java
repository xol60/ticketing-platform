package com.ticketing.payment.dto.response;

import com.ticketing.payment.domain.model.PaymentStatus;
import lombok.Builder;
import lombok.Getter;
import lombok.extern.jackson.Jacksonized;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Also stored as JSON in Redis (PaymentReadCache): {@code @Jacksonized} lets Jackson read it back through the builder. */
@Getter
@Builder
@Jacksonized
public class PaymentResponse {

    private UUID id;
    private String orderId;
    private String userId;
    private String ticketId;
    private BigDecimal amount;
    private PaymentStatus status;
    private String paymentReference;
    private String failureReason;
    private int attemptCount;
    private Instant createdAt;
    private Instant updatedAt;
}
