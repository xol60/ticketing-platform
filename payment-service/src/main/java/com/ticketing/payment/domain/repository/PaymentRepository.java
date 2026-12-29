package com.ticketing.payment.domain.repository;

import com.ticketing.payment.domain.model.Payment;
import com.ticketing.payment.domain.model.PaymentStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByOrderId(String orderId);

    Page<Payment> findByStatus(PaymentStatus status, Pageable pageable);

    /**
     * Locks and returns the oldest due payment (PENDING: a charge to attempt;
     * CANCELLATION_REQUESTED: a cancel to finish; REFUND_REQUESTED: a refund to
     * give) that no other transaction has locked. Must run inside a transaction:
     * the row stays locked until it commits.
     *
     * <p>{@code FOR UPDATE} locks the row it returns. {@code SKIP LOCKED} makes a
     * second worker running this at the same moment, in this pod or another, pass
     * over that locked row and take the next one, instead of waiting for it.
     * So N workers take N different payments, and none waits on another.
     *
     * <p>"Due" means {@code next_retry_at <= now}. The caller pushes
     * {@code next_retry_at} forward (the claim lease) before committing, so once
     * the lock is gone the row is no longer due while its gateway call runs.
     * Hits {@code idx_payments_retry_due} (partial index on these statuses, V5).
     */
    @Query(value = """
            SELECT * FROM payments
            WHERE status IN ('PENDING', 'CANCELLATION_REQUESTED', 'REFUND_REQUESTED')
              AND next_retry_at <= :now
            ORDER BY next_retry_at
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<Payment> lockNextDue(@Param("now") Instant now);
}
