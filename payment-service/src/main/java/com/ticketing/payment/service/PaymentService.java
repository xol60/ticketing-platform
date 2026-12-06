package com.ticketing.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.common.events.PaymentCancelCommand;
import com.ticketing.common.events.PaymentChargeCommand;
import com.ticketing.common.events.NotificationSendCommand;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.payment.domain.model.Payment;
import com.ticketing.payment.domain.model.PaymentStatus;
import com.ticketing.payment.domain.repository.PaymentRepository;
import com.ticketing.payment.dto.response.PaymentResponse;
import com.ticketing.payment.kafka.PaymentEventPublisher;
import com.ticketing.payment.mapper.PaymentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Core payment processing service.
 *
 * <h3>Retry strategy — watchdog pattern</h3>
 * The consumer thread no longer blocks on gateway calls or sleeps between retries.
 * Instead:
 * <ol>
 *   <li>{@link #processPayment} saves a {@code PENDING} record with
 *       {@code nextRetryAt = now()} and returns immediately, freeing the
 *       Kafka consumer thread to poll the next message.</li>
 *   <li>{@link com.ticketing.payment.watchdog.PaymentRetryWatchdog} runs several
 *       workers for the life of the app; each calls {@link #processNextDue} in a
 *       loop and pauses briefly when nothing is due.</li>
 *   <li>{@link #processNextDue} takes one due row ({@code FOR UPDATE SKIP LOCKED},
 *       then {@code nextRetryAt = now + 30s} so no other worker or pod takes it),
 *       calls the gateway, then writes SUCCESS or schedules the next backoff /
 *       marks FAILED.</li>
 * </ol>
 * Up to 3 attempts with backoffs of 5 s / 15 s after failures, and none after
 * the charge deadline (end of the ticket's hold): past it the payment ends
 * FAILED with {@code TICKET_HOLD_EXPIRED}, uncharged.
 *
 * <h3>Cancellation / refund handling</h3>
 * A {@link PaymentCancelCommand} can arrive at any point:
 * <ul>
 *   <li><b>While status = PENDING, no gateway call in flight</b>: marked
 *       {@code CANCELLATION_REQUESTED}; the watchdog picks it up when
 *       {@code nextRetryAt} is due and ends it FAILED — nothing was charged.</li>
 *   <li><b>While a gateway call is in flight (PENDING, claim lease in the future)</b>:
 *       same mark; {@link #processNextDue} checks after the gateway responds and
 *       refunds if the charge succeeded, or ends it FAILED if it did not.</li>
 *   <li><b>After gateway already returned success (status = SUCCESS)</b>:
 *       {@link #cancelPayment} calls {@code gateway.refund()} immediately.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentService {

    static final int      MAX_ATTEMPTS = 3;
    /** Backoffs in seconds after attempt 1, 2 (attempt 3 is the last — no backoff needed). */
    static final long[]   BACKOFF_S    = {5L, 15L};
    /**
     * Watchdog "claim lease": next_retry_at is pushed this far into the future
     * before the gateway call so no other worker (this pod or another) takes the
     * same row meanwhile.  Must be longer than the worst-case gateway round-trip.
     */
    static final Duration CLAIM_LEASE  = Duration.ofSeconds(30);
    /** How many times a read-modify-save that lost a race with another thread is run. */
    static final int      CONFLICT_RUNS = 3;

    private static final String   REDIS_PREFIX = "payment:";
    private static final Duration REDIS_TTL    = Duration.ofMinutes(5);

    private final PaymentRepository      paymentRepository;
    private final ExternalPaymentGateway gateway;
    private final PaymentEventPublisher  publisher;
    private final PaymentMapper          mapper;
    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper           objectMapper;
    private final TransactionTemplate    txTemplate;

    // ── Command: charge ──────────────────────────────────────────────────────

    /**
     * Called by the Kafka consumer for a {@link PaymentChargeCommand}.
     *
     * <p>Saves a {@code PENDING} record and returns immediately — no blocking,
     * no sleeping.  The actual gateway call is handled by
     * {@link com.ticketing.payment.watchdog.PaymentRetryWatchdog}.
     */
    @CacheEvict(value = "payments", key = "#cmd.orderId")
    public void processPayment(PaymentChargeCommand cmd) {
        log.info("[PaymentService] Scheduling payment for orderId={} sagaId={}", cmd.getOrderId(), cmd.getSagaId());

        txTemplate.execute(status -> {
            // Idempotency: if the record already exists (Kafka at-least-once re-delivery)
            // do not reset it — it may already be in a non-PENDING state.
            if (paymentRepository.findByOrderId(cmd.getOrderId()).isPresent()) {
                log.info("[PaymentService] Duplicate PaymentChargeCommand for orderId={} — skipping", cmd.getOrderId());
                return null;
            }
            Payment p = Payment.builder()
                    .id(UUID.randomUUID())
                    .orderId(cmd.getOrderId())
                    .userId(cmd.getUserId())
                    .ticketId(cmd.getTicketId())
                    .amount(cmd.getAmount())
                    .sagaId(cmd.getSagaId())
                    .traceId(cmd.getTraceId())
                    .status(PaymentStatus.PENDING)
                    .attemptCount(0)
                    .nextRetryAt(Instant.now())   // due immediately
                    .chargeDeadline(cmd.getChargeDeadline())
                    .build();
            paymentRepository.save(p);
            log.info("[PaymentService] Payment record created orderId={} nextRetryAt=now", cmd.getOrderId());
            return null;
        });
    }

    // ── Watchdog entry point ─────────────────────────────────────────────────

    /**
     * One step of one watchdog worker: takes the oldest due payment that nobody
     * else holds and moves it on, by charging it or by ending it without a charge.
     * {@link com.ticketing.payment.watchdog.PaymentRetryWatchdog} runs several
     * workers, each calling this again and again, pausing when it returns {@code false}.
     *
     * <h4>Taking a payment: row lock + lease</h4>
     * Step 1 is one short transaction. {@link PaymentRepository#lockNextDue} locks
     * the row ({@code FOR UPDATE SKIP LOCKED}): a worker doing the same at the same
     * moment, here or in another pod, skips it and takes the next one. Before the
     * commit releases the lock, step 1 pushes {@code nextRetryAt} forward by
     * {@link #CLAIM_LEASE}, so the row is no longer due while the gateway call runs.
     *
     * <h4>Gateway call outside TX</h4>
     * The gateway call holds no DB connection, so slow gateway I/O never
     * exhausts the payment connection pool.
     *
     * @return {@code false} when no payment is due: the worker can pause before looking again
     */
    public boolean processNextDue() {
        Taken taken = txTemplate.execute(tx -> takeNextDue());
        if (!taken.found()) return false;
        if (taken.job() != null) charge(taken.job());
        return true;
    }

    /** Step 1, inside the transaction: lock the next due payment, then decide what it needs. */
    private Taken takeNextDue() {
        Instant now = Instant.now();
        Payment p = paymentRepository.lockNextDue(now).orElse(null);
        if (p == null) return Taken.NONE_DUE;

        // Cancelled with no gateway call in flight: nothing was charged, so
        // nothing to refund. The saga asked for this and has already compensated,
        // so no event goes back to it.
        if (p.getStatus() == PaymentStatus.CANCELLATION_REQUESTED) {
            log.info("[Watchdog] Cancelled before any charge orderId={}", p.getOrderId());
            failWithoutCharge(p, "CANCELLED_BEFORE_CHARGE");
            return Taken.SETTLED;
        }

        // The ticket's hold is over: charging now would take money for a ticket
        // that is being (or has been) released. Fail instead, and tell the saga,
        // which releases the ticket and fails the order. A charge that started
        // before the deadline is covered by ticket-service's CHARGE_GRACE.
        if (p.getChargeDeadline() != null && now.isAfter(p.getChargeDeadline())) {
            log.warn("[Watchdog] Charge deadline passed orderId={} deadline={} attempts so far={} — not charging",
                    p.getOrderId(), p.getChargeDeadline(), p.getAttemptCount());
            failWithoutCharge(p, ErrorCode.TICKET_HOLD_EXPIRED.name());
            publisher.publishPaymentFailedDirect(
                    p.getTraceId(), p.getSagaId(), p.getOrderId(), p.getUserId(),
                    ErrorCode.TICKET_HOLD_EXPIRED.name(), p.getAttemptCount());
            return Taken.SETTLED;
        }

        int nextAttempt = p.getAttemptCount() + 1;
        if (nextAttempt > MAX_ATTEMPTS) {
            // Safety net; normally the last declined attempt ends it (step 3b).
            log.warn("[Watchdog] Exhausted retries for orderId={}", p.getOrderId());
            markFailed(p, "Max attempts exhausted");
            publishFailed(p.getTraceId(), p.getSagaId(), p.getOrderId(), p.getUserId(), "Max attempts exhausted");
            return Taken.SETTLED;
        }

        // The lease: not due again until it ends, so nobody else takes it meanwhile.
        p.setAttemptCount(nextAttempt);
        p.setNextRetryAt(now.plus(CLAIM_LEASE));
        paymentRepository.save(p);
        return Taken.toCharge(new ChargeJob(p.getId(), p.getOrderId(), p.getSagaId(),
                p.getTraceId(), p.getUserId(), p.getAmount(), nextAttempt));
    }

    /** Steps 2 and 3 for a payment step 1 took: the gateway call, then its outcome. */
    private void charge(ChargeJob job) {
        // ── Step 2: call gateway (no DB connection held) ─────────────────────
        log.info("[Watchdog] Charging orderId={} attempt={}/{}", job.orderId(), job.attempt(), MAX_ATTEMPTS);
        String ref;
        try {
            ref = gateway.charge(job.orderId(), job.attempt()).reference();
        } catch (ExternalPaymentGateway.PaymentGatewayException ex) {
            // ── Step 3b: declined — schedule the next attempt, or give up ────
            log.warn("[Watchdog] Charge failed orderId={} attempt={}: {}", job.orderId(), job.attempt(), ex.getMessage());
            boolean gaveUp = inTxRetryingOnConflict(tx -> recordDeclined(job, ex.getMessage()));
            if (gaveUp) {
                publishFailed(job.traceId(), job.sagaId(), job.orderId(), job.userId(), ex.getMessage());
            }
            return;
        }

        // ── Step 3a: charged ─────────────────────────────────────────────────
        // Events go out only after the commit: a run that loses a race and is
        // run again (see inTxRetryingOnConflict) must not have announced anything.
        boolean cancelledMeanwhile = inTxRetryingOnConflict(tx -> recordCharged(job, ref));
        if (cancelledMeanwhile) {
            gateway.refund(job.orderId(), ref);
            publisher.publishPaymentRefundedDirect(
                    job.traceId(), job.sagaId(), job.orderId(), job.userId(),
                    job.amount(), ref, "CANCELLATION_REQUESTED_MID_FLIGHT");
        } else {
            publisher.publishPaymentSucceededDirect(
                    job.traceId(), job.sagaId(), job.orderId(), job.userId(), job.amount(), ref);
        }
    }

    /**
     * Step 3a, in a transaction: the card was charged.
     * @return true if a cancel landed during the call, so the charge must be refunded
     */
    private boolean recordCharged(ChargeJob job, String ref) {
        Payment fresh = paymentRepository.findById(job.paymentId()).orElseThrow();
        boolean cancelled = fresh.getStatus() == PaymentStatus.CANCELLATION_REQUESTED;
        fresh.setStatus(cancelled ? PaymentStatus.REFUNDED : PaymentStatus.SUCCESS);
        fresh.setPaymentReference(ref);
        fresh.setNextRetryAt(null);
        paymentRepository.save(fresh);
        redisTemplate.delete(REDIS_PREFIX + fresh.getOrderId());
        if (cancelled) {
            log.warn("[Watchdog] Cancellation mid-flight for orderId={} — refunding ref={}", job.orderId(), ref);
        } else {
            log.info("[Watchdog] Payment SUCCESS orderId={} ref={}", job.orderId(), ref);
        }
        return cancelled;
    }

    /**
     * Step 3b, in a transaction: the charge was declined.
     * @return true if this was the last attempt, so the saga must be told it failed
     */
    private boolean recordDeclined(ChargeJob job, String reason) {
        Payment fresh = paymentRepository.findById(job.paymentId()).orElse(null);
        if (fresh == null) return false;
        if (fresh.getStatus() == PaymentStatus.CANCELLATION_REQUESTED) {
            // Cancelled while this attempt was in flight, and the attempt failed:
            // no money moved, so the cancel is simply done.
            failWithoutCharge(fresh, "CANCELLED_BEFORE_CHARGE");
            return false;
        }
        if (fresh.getStatus() != PaymentStatus.PENDING) return false;

        if (job.attempt() >= MAX_ATTEMPTS) {
            markFailed(fresh, reason);
            return true;
        }
        // Backoff before the next attempt: the row is due again then.
        long backoffSec = BACKOFF_S[job.attempt() - 1];
        fresh.setNextRetryAt(Instant.now().plusSeconds(backoffSec));
        paymentRepository.save(fresh);
        log.info("[Watchdog] Retry scheduled for orderId={} in {}s (attempt {}/{})",
                job.orderId(), backoffSec, job.attempt(), MAX_ATTEMPTS);
        return false;
    }

    // ── Command: cancel / refund ─────────────────────────────────────────────

    /**
     * Handles a {@link PaymentCancelCommand} from the saga orchestrator.
     * Idempotent: a second cancel on an already-REFUNDED or FAILED record is a no-op.
     *
     * <p>A watchdog worker may save the same row at the same moment (taking it, or
     * recording the gateway's answer). Whoever commits second fails the
     * {@code @Version} check; for the cancel that would mean the cancel is lost,
     * so it runs again on the new state (see {@link #inTxRetryingOnConflict}).
     */
    @CacheEvict(value = "payments", key = "#cmd.orderId")
    public void cancelPayment(PaymentCancelCommand cmd) {
        log.warn("[PaymentService] Cancel requested for orderId={} sagaId={} ref={}",
                cmd.getOrderId(), cmd.getSagaId(), cmd.getPaymentReference());

        Refund refund = inTxRetryingOnConflict(tx -> markCancelled(cmd));

        // Refund call outside TX — no DB connection held during network I/O
        if (refund != null) {
            gateway.refund(cmd.getOrderId(), refund.reference());
            publisher.publishPaymentRefundedDirect(
                    cmd.getTraceId(), cmd.getSagaId(),
                    cmd.getOrderId(), refund.userId(),
                    refund.amount(), refund.reference(), "SAGA_CANCEL");
        }
    }

    /**
     * The cancel's transaction.
     * @return the charge to refund, or null when nothing was charged
     */
    private Refund markCancelled(PaymentCancelCommand cmd) {
        Payment payment = paymentRepository.findByOrderId(cmd.getOrderId()).orElse(null);
        if (payment == null) {
            log.warn("[PaymentService] Cancel: no payment record for orderId={}", cmd.getOrderId());
            return null;
        }

        switch (payment.getStatus()) {
            case PENDING -> {
                // Not charged yet. Mark it; whoever touches it next finishes it:
                //  - a gateway call in flight: its outcome refunds (success) or ends it (failure);
                //  - otherwise the watchdog, once next_retry_at is due, ends it FAILED, no charge.
                // next_retry_at is kept: it still says when no call can be in flight
                // (end of the claim lease or of the backoff). Nulling it, as before,
                // hid the row from the watchdog for good.
                log.info("[PaymentService] Cancel: marking CANCELLATION_REQUESTED orderId={}", cmd.getOrderId());
                payment.setStatus(PaymentStatus.CANCELLATION_REQUESTED);
                paymentRepository.save(payment);
                redisTemplate.delete(REDIS_PREFIX + cmd.getOrderId());
                return null;
            }
            case SUCCESS -> {
                // Already charged — refund (after the commit)
                log.warn("[PaymentService] Cancel: refunding SUCCESS payment orderId={} ref={}",
                        cmd.getOrderId(), payment.getPaymentReference());
                payment.setStatus(PaymentStatus.REFUNDED);
                payment.setNextRetryAt(null);
                paymentRepository.save(payment);
                redisTemplate.delete(REDIS_PREFIX + cmd.getOrderId());
                return new Refund(payment.getPaymentReference(), payment.getAmount(), payment.getUserId());
            }
            case CANCELLATION_REQUESTED, REFUNDED -> {
                log.info("[PaymentService] Cancel: already in progress/done orderId={} status={}",
                        cmd.getOrderId(), payment.getStatus());
                return null;
            }
            case FAILED -> {
                log.info("[PaymentService] Cancel: no-op for orderId={} (already failed)", cmd.getOrderId());
                return null;
            }
        }
        return null;
    }

    // ── Read path ────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    // sync=true: stampede protection — coalesce concurrent misses on the same orderId.
    @Cacheable(value = "payments", key = "#orderId", sync = true)
    public PaymentResponse getPaymentByOrderId(String orderId) {
        String cached = redisTemplate.opsForValue().get(REDIS_PREFIX + orderId);
        if (cached != null) {
            try {
                return objectMapper.readValue(cached, PaymentResponse.class);
            } catch (Exception e) {
                log.warn("[PaymentService] Redis cache deser failed for orderId={}", orderId);
            }
        }
        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new com.ticketing.payment.exception.PaymentNotFoundException(orderId));
        PaymentResponse response = mapper.toResponse(payment);
        try {
            redisTemplate.opsForValue().set(REDIS_PREFIX + orderId,
                    objectMapper.writeValueAsString(response), REDIS_TTL);
        } catch (Exception e) {
            log.warn("[PaymentService] Failed to cache payment for orderId={}", orderId);
        }
        return response;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Runs a read-modify-save transaction, and runs it again if another thread
     * saved the same payment in between: the {@code @Version} check then fails
     * at commit and nothing of this run is kept. Each body re-reads the row
     * first, so the next run decides on the new state (for example sees a cancel
     * that just landed) instead of losing its own change.
     */
    private <T> T inTxRetryingOnConflict(TransactionCallback<T> body) {
        for (int run = 1; ; run++) {
            try {
                return txTemplate.execute(body);
            } catch (OptimisticLockingFailureException ex) {
                if (run >= CONFLICT_RUNS) throw ex;
                log.info("[PaymentService] Payment saved by another thread meanwhile, running again ({}/{})",
                        run + 1, CONFLICT_RUNS);
            }
        }
    }

    /** Ends a payment that never charged anyone: no money moved, nothing to refund. */
    private void failWithoutCharge(Payment payment, String reason) {
        payment.setStatus(PaymentStatus.FAILED);
        payment.setFailureReason(reason);
        payment.setNextRetryAt(null);
        paymentRepository.save(payment);
        redisTemplate.delete(REDIS_PREFIX + payment.getOrderId());
    }

    /** Ends a payment whose attempts all failed. The events go out via {@link #publishFailed}. */
    private void markFailed(Payment payment, String reason) {
        payment.setStatus(PaymentStatus.FAILED);
        payment.setFailureReason(reason);
        payment.setNextRetryAt(null);
        payment.setAttemptCount(MAX_ATTEMPTS);
        paymentRepository.save(payment);
        redisTemplate.delete(REDIS_PREFIX + payment.getOrderId());
        log.error("[PaymentService] Payment FAILED after {} attempts orderId={}",
                MAX_ATTEMPTS, payment.getOrderId());
    }

    /** Tells the saga, the DLQ and the admins that a payment failed after all its attempts. */
    private void publishFailed(String traceId, String sagaId, String orderId, String userId, String reason) {
        publisher.publishPaymentFailedDirect(traceId, sagaId, orderId, userId, reason, MAX_ATTEMPTS);
        publisher.publishPaymentDlqDirect(traceId, sagaId, orderId, userId, reason, MAX_ATTEMPTS);
        publisher.publishAdminNotificationDirect(traceId, sagaId, orderId, userId, reason);
    }

    /** A charge step 1 decided to make: what steps 2 and 3 need, read while the row was locked. */
    private record ChargeJob(UUID paymentId, String orderId, String sagaId, String traceId,
                             String userId, BigDecimal amount, int attempt) {}

    /**
     * Step 1's answer. {@code found}: a due payment was there. {@code job}: the
     * charge to make, or null when step 1 already ended the payment.
     */
    private record Taken(boolean found, ChargeJob job) {
        static final Taken NONE_DUE = new Taken(false, null);
        static final Taken SETTLED  = new Taken(true, null);
        static Taken toCharge(ChargeJob job) { return new Taken(true, job); }
    }

    /** A charge a cancel must refund, read inside the cancel's transaction. */
    private record Refund(String reference, BigDecimal amount, String userId) {}
}
