package com.ticketing.payment.service;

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
import com.ticketing.payment.service.ExternalPaymentGateway.PaymentGatewayException;
import com.ticketing.payment.service.ExternalPaymentGateway.PaymentResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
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
 * <h3>No answer is not a no</h3>
 * The gateway and our database cannot commit together. A timeout, a crash or a
 * failed commit can leave a charge made and not written down. So:
 * <ul>
 *   <li>Before a charge is sent, {@code chargeInDoubt} is committed; only the
 *       commit that records the answer clears it.</li>
 *   <li>A row taken again while still in doubt is asked for again under the
 *       <em>same</em> attempt number, which the gateway answers without charging
 *       twice (see {@link ExternalPaymentGateway}).</li>
 *   <li>If the charge is no longer wanted by then (cancelled, or the hold is
 *       over), {@link ExternalPaymentGateway#find} tells whether it was made:
 *       if so it is refunded, and only if not does the payment end FAILED.</li>
 * </ul>
 *
 * <h3>Cancellation / refund handling</h3>
 * A {@link PaymentCancelCommand} can arrive at any point:
 * <ul>
 *   <li><b>PENDING</b>: marked {@code CANCELLATION_REQUESTED}. A gateway call in
 *       flight then ends in a refund if it charged. Otherwise the watchdog picks
 *       the row up when {@code nextRetryAt} is due and ends it.</li>
 *   <li><b>SUCCESS</b>: marked {@code REFUND_REQUESTED}.</li>
 * </ul>
 * Every refund goes the same way: {@code REFUND_REQUESTED} is committed first,
 * then a worker calls {@code gateway.refund()}, again and again until it goes
 * through, and only then writes {@code REFUNDED}.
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
    /** How soon to ask again after a charge got no answer. Short: the ticket is on hold meanwhile. */
    static final Duration ASK_AGAIN    = Duration.ofSeconds(5);
    /** How many times a read-modify-save that lost a race with another thread is run. */
    static final int      CONFLICT_RUNS = 3;

    // Why a payment ended without the buyer paying: kept in failure_reason.
    private static final String HOLD_EXPIRED            = ErrorCode.TICKET_HOLD_EXPIRED.name();
    private static final String SAGA_CANCEL             = "SAGA_CANCEL";
    private static final String CANCELLED_BEFORE_CHARGE = "CANCELLED_BEFORE_CHARGE";
    private static final String CANCELLED_MID_FLIGHT    = "CANCELLATION_REQUESTED_MID_FLIGHT";

    private final PaymentRepository      paymentRepository;
    private final ExternalPaymentGateway gateway;
    private final PaymentEventPublisher  publisher;
    private final PaymentMapper          mapper;
    private final PaymentReadCache       readCache;
    private final TransactionTemplate    txTemplate;

    // ── Command: charge ──────────────────────────────────────────────────────

    /**
     * Called by the Kafka consumer for a {@link PaymentChargeCommand}.
     *
     * <p>Saves a {@code PENDING} record and returns immediately — no blocking,
     * no sleeping.  The actual gateway call is handled by
     * {@link com.ticketing.payment.watchdog.PaymentRetryWatchdog}.
     */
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
        if (taken.gatewayCall() != null) taken.gatewayCall().run();
        return true;
    }

    /** Step 1, inside the transaction: lock the next due payment, then decide what it needs. */
    private Taken takeNextDue() {
        Instant now = Instant.now();
        Payment p = paymentRepository.lockNextDue(now).orElse(null);
        if (p == null) return Taken.NONE_DUE;

        if (p.getStatus() == PaymentStatus.REFUND_REQUESTED) {
            lease(p, now);
            RefundJob job = new RefundJob(p.getId(), p.getOrderId(), p.getSagaId(), p.getTraceId(),
                    p.getUserId(), p.getAmount(), p.getPaymentReference(), p.getFailureReason());
            return Taken.toCall(() -> refund(job));
        }

        boolean cancelled = p.getStatus() == PaymentStatus.CANCELLATION_REQUESTED;
        boolean holdOver  = p.getChargeDeadline() != null && now.isAfter(p.getChargeDeadline());

        // Nobody wants this charge any more, but an earlier call never told us
        // whether it was made. Ending the payment here would keep the buyer's money.
        if (p.isChargeInDoubt() && (cancelled || holdOver)) {
            lease(p, now);
            ChargeJob job = jobFor(p);
            return Taken.toCall(() -> settleUnwanted(job));
        }

        // Cancelled with no charge made: nothing to refund. The saga asked for this
        // and has already compensated, so no event goes back to it.
        if (cancelled) {
            log.info("[Watchdog] Cancelled before any charge orderId={}", p.getOrderId());
            failWithoutCharge(p, CANCELLED_BEFORE_CHARGE);
            return Taken.SETTLED;
        }

        // The ticket's hold is over: charging now would take money for a ticket
        // that is being (or has been) released. Fail instead, and tell the saga,
        // which releases the ticket and fails the order. A charge that started
        // before the deadline is covered by ticket-service's CHARGE_GRACE.
        if (holdOver) {
            log.warn("[Watchdog] Charge deadline passed orderId={} deadline={} attempts so far={} — not charging",
                    p.getOrderId(), p.getChargeDeadline(), p.getAttemptCount());
            failWithoutCharge(p, HOLD_EXPIRED);
            publishHoldExpired(jobFor(p));
            return Taken.SETTLED;
        }

        // A charge in doubt keeps its number: under a new one the gateway would
        // take it for another charge.
        int attempt = p.isChargeInDoubt() ? p.getAttemptCount() : p.getAttemptCount() + 1;
        if (attempt > MAX_ATTEMPTS) {
            // Safety net; normally the last declined attempt ends it (step 3b).
            log.warn("[Watchdog] Exhausted retries for orderId={}", p.getOrderId());
            markFailed(p, "Max attempts exhausted");
            publishFailed(p.getTraceId(), p.getSagaId(), p.getOrderId(), p.getUserId(), "Max attempts exhausted");
            return Taken.SETTLED;
        }

        p.setAttemptCount(attempt);
        p.setChargeInDoubt(true);
        lease(p, now);
        ChargeJob job = jobFor(p);
        return Taken.toCall(() -> charge(job));
    }

    /** Not due again until the lease ends, so nobody else takes the row during the gateway call. */
    private void lease(Payment p, Instant now) {
        p.setNextRetryAt(now.plus(CLAIM_LEASE));
        paymentRepository.save(p);
    }

    /** Steps 2 and 3 for a payment step 1 took: the gateway call, then its outcome. */
    private void charge(ChargeJob job) {
        // ── Step 2: call gateway (no DB connection held) ─────────────────────
        log.info("[Watchdog] Charging orderId={} attempt={}/{}", job.orderId(), job.attempt(), MAX_ATTEMPTS);
        PaymentResult answer;
        try {
            answer = gateway.charge(job.orderId(), job.attempt());
        } catch (PaymentGatewayException ex) {
            // The card may have been charged. The row stays in doubt; ask again soon.
            log.warn("[Watchdog] No answer for orderId={} attempt={}, asking again in {}s: {}",
                    job.orderId(), job.attempt(), ASK_AGAIN.toSeconds(), ex.getMessage());
            inTxRetryingOnConflict(tx -> askAgainSoon(job));
            return;
        }

        if (!answer.success()) {
            // ── Step 3b: declined — schedule the next attempt, or give up ────
            log.warn("[Watchdog] Charge declined orderId={} attempt={}: {}",
                    job.orderId(), job.attempt(), answer.failureReason());
            boolean gaveUp = inTxRetryingOnConflict(tx -> recordDeclined(job, answer.failureReason()));
            if (gaveUp) {
                publishFailed(job.traceId(), job.sagaId(), job.orderId(), job.userId(), answer.failureReason());
            }
            return;
        }

        // ── Step 3a: charged ─────────────────────────────────────────────────
        // Events go out only after the commit: a run that loses a race and is
        // run again (see inTxRetryingOnConflict) must not have announced anything.
        boolean paid = inTxRetryingOnConflict(tx -> recordCharged(job, answer.reference()));
        if (paid) {
            publisher.publishPaymentSucceededDirect(job.traceId(), job.sagaId(),
                    job.orderId(), job.userId(), job.amount(), answer.reference());
        }
    }

    /**
     * Whether this job's answer is still missing. A call that outlasts its lease
     * overlaps with the worker that took the row next, and both get the same
     * answer from the gateway: the first one records it, the second changes nothing.
     */
    private static boolean awaitsAnswer(Payment p, ChargeJob job) {
        return p.isChargeInDoubt() && p.getAttemptCount() == job.attempt();
    }

    /** After a charge without an answer, in a transaction. If this fails too, the lease brings the row back. */
    private Void askAgainSoon(ChargeJob job) {
        Payment fresh = paymentRepository.findById(job.paymentId()).orElseThrow();
        if (awaitsAnswer(fresh, job)) {
            fresh.setNextRetryAt(Instant.now().plus(ASK_AGAIN));
            paymentRepository.save(fresh);
        }
        return null;
    }

    /**
     * Step 3a, in a transaction: the card was charged.
     * @return true if the payment is now SUCCESS, so the saga must be told; false
     *         if a cancel landed during the call, so the charge will be refunded
     */
    private boolean recordCharged(ChargeJob job, String ref) {
        Payment fresh = paymentRepository.findById(job.paymentId()).orElseThrow();
        if (!awaitsAnswer(fresh, job)) return false;
        fresh.setPaymentReference(ref);
        if (fresh.getStatus() == PaymentStatus.CANCELLATION_REQUESTED) {
            log.warn("[Watchdog] Cancellation mid-flight for orderId={} — refunding ref={}", job.orderId(), ref);
            requestRefund(fresh, CANCELLED_MID_FLIGHT);
            return false;
        }
        fresh.setStatus(PaymentStatus.SUCCESS);
        fresh.setChargeInDoubt(false);
        fresh.setNextRetryAt(null);
        paymentRepository.save(fresh);
        readCache.putAfterCommit(fresh);
        log.info("[Watchdog] Payment SUCCESS orderId={} ref={}", job.orderId(), ref);
        return true;
    }

    /**
     * Step 3b, in a transaction: the charge was declined.
     * @return true if this was the last attempt, so the saga must be told it failed
     */
    private boolean recordDeclined(ChargeJob job, String reason) {
        Payment fresh = paymentRepository.findById(job.paymentId()).orElse(null);
        if (fresh == null || !awaitsAnswer(fresh, job)) return false;
        if (fresh.getStatus() == PaymentStatus.CANCELLATION_REQUESTED) {
            // Cancelled while this attempt was in flight, and the attempt failed:
            // no money moved, so the cancel is simply done.
            failWithoutCharge(fresh, CANCELLED_BEFORE_CHARGE);
            return false;
        }

        if (job.attempt() >= MAX_ATTEMPTS) {
            markFailed(fresh, reason);
            return true;
        }
        // Backoff before the next attempt: the row is due again then.
        long backoffSec = BACKOFF_S[job.attempt() - 1];
        fresh.setChargeInDoubt(false);
        fresh.setNextRetryAt(Instant.now().plusSeconds(backoffSec));
        paymentRepository.save(fresh);
        log.info("[Watchdog] Retry scheduled for orderId={} in {}s (attempt {}/{})",
                job.orderId(), backoffSec, job.attempt(), MAX_ATTEMPTS);
        return false;
    }

    /**
     * Ends a payment that is no longer wanted while a charge is in doubt: asks
     * the gateway whether it was made, and refunds it if so. Without an answer
     * nothing changes, and the row is taken again when its lease ends.
     */
    private void settleUnwanted(ChargeJob job) {
        Optional<PaymentResult> found;
        try {
            found = gateway.find(job.orderId(), job.attempt());
        } catch (PaymentGatewayException ex) {
            log.error("[Watchdog] Cannot tell if orderId={} attempt={} was charged, asking again in {}s: {}",
                    job.orderId(), job.attempt(), CLAIM_LEASE.toSeconds(), ex.getMessage());
            return;
        }
        String ref = found.filter(PaymentResult::success).map(PaymentResult::reference).orElse(null);
        log.warn("[Watchdog] Unwanted charge in doubt orderId={} attempt={}: {}", job.orderId(), job.attempt(),
                ref == null ? "never made" : "made, refunding ref=" + ref);
        boolean holdExpired = inTxRetryingOnConflict(tx -> recordUnwanted(job, ref));
        if (holdExpired) publishHoldExpired(job);
    }

    /**
     * {@link #settleUnwanted}'s transaction.
     * @param ref the charge to refund, or null when none was made
     * @return true if the hold ran out rather than the saga cancelling, so the saga must be told
     */
    private boolean recordUnwanted(ChargeJob job, String ref) {
        Payment fresh = paymentRepository.findById(job.paymentId()).orElseThrow();
        if (!awaitsAnswer(fresh, job)) return false;
        boolean cancelled = fresh.getStatus() == PaymentStatus.CANCELLATION_REQUESTED;
        if (ref != null) {
            fresh.setPaymentReference(ref);
            requestRefund(fresh, cancelled ? CANCELLED_MID_FLIGHT : HOLD_EXPIRED);
        } else {
            failWithoutCharge(fresh, cancelled ? CANCELLED_BEFORE_CHARGE : HOLD_EXPIRED);
        }
        return !cancelled;
    }

    /**
     * Gives the money back, for a payment that is REFUND_REQUESTED. If the gateway
     * does not confirm, or the commit after it fails, the row is taken again when
     * its lease ends. The gateway refunds one reference once, so repeating is safe.
     */
    private void refund(RefundJob job) {
        try {
            gateway.refund(job.orderId(), job.reference());
        } catch (PaymentGatewayException ex) {
            log.error("[Watchdog] Refund not confirmed, buyer still owed orderId={} ref={}, trying again in {}s: {}",
                    job.orderId(), job.reference(), CLAIM_LEASE.toSeconds(), ex.getMessage());
            return;
        }
        boolean recorded = inTxRetryingOnConflict(tx -> recordRefunded(job));
        if (recorded) {
            publisher.publishPaymentRefundedDirect(job.traceId(), job.sagaId(), job.orderId(),
                    job.userId(), job.amount(), job.reference(), job.reason());
        }
    }

    private boolean recordRefunded(RefundJob job) {
        Payment fresh = paymentRepository.findById(job.paymentId()).orElseThrow();
        if (fresh.getStatus() != PaymentStatus.REFUND_REQUESTED) return false;
        fresh.setStatus(PaymentStatus.REFUNDED);
        fresh.setNextRetryAt(null);
        paymentRepository.save(fresh);
        readCache.putAfterCommit(fresh);
        log.info("[Watchdog] Payment REFUNDED orderId={} ref={}", job.orderId(), job.reference());
        return true;
    }

    // ── Command: cancel / refund ─────────────────────────────────────────────

    /**
     * Handles a {@link PaymentCancelCommand} from the saga orchestrator. Only
     * writes down what must happen; the watchdog's workers do it, and keep at it
     * if the gateway is unreachable. Idempotent: a second cancel is a no-op.
     *
     * <p>A watchdog worker may save the same row at the same moment (taking it, or
     * recording the gateway's answer). Whoever commits second fails the
     * {@code @Version} check; for the cancel that would mean the cancel is lost,
     * so it runs again on the new state (see {@link #inTxRetryingOnConflict}).
     */
    public void cancelPayment(PaymentCancelCommand cmd) {
        log.warn("[PaymentService] Cancel requested for orderId={} sagaId={} ref={}",
                cmd.getOrderId(), cmd.getSagaId(), cmd.getPaymentReference());
        inTxRetryingOnConflict(tx -> markCancelled(cmd));
    }

    /** The cancel's transaction. */
    private Void markCancelled(PaymentCancelCommand cmd) {
        Payment payment = paymentRepository.findByOrderId(cmd.getOrderId()).orElse(null);
        if (payment == null) {
            log.warn("[PaymentService] Cancel: no payment record for orderId={}", cmd.getOrderId());
            return null;
        }

        switch (payment.getStatus()) {
            case PENDING -> {
                // Mark it; whoever touches it next finishes it:
                //  - a gateway call in flight: its outcome refunds (success) or ends it (failure);
                //  - otherwise the watchdog, once next_retry_at is due.
                // next_retry_at is kept: it still says when no call can be in flight
                // (end of the claim lease or of the backoff). Nulling it, as before,
                // hid the row from the watchdog for good.
                log.info("[PaymentService] Cancel: marking CANCELLATION_REQUESTED orderId={}", cmd.getOrderId());
                payment.setStatus(PaymentStatus.CANCELLATION_REQUESTED);
                paymentRepository.save(payment);
                readCache.putAfterCommit(payment);
            }
            case SUCCESS -> {
                log.warn("[PaymentService] Cancel: refunding SUCCESS payment orderId={} ref={}",
                        cmd.getOrderId(), payment.getPaymentReference());
                requestRefund(payment, SAGA_CANCEL);
            }
            case CANCELLATION_REQUESTED, REFUND_REQUESTED, REFUNDED ->
                log.info("[PaymentService] Cancel: already in progress/done orderId={} status={}",
                        cmd.getOrderId(), payment.getStatus());
            case FAILED ->
                log.info("[PaymentService] Cancel: no-op for orderId={} (already failed)", cmd.getOrderId());
        }
        return null;
    }

    // ── Read path ────────────────────────────────────────────────────────────

    /** Redis copy first (settled payments only, see {@link PaymentReadCache}), else the read replica. */
    @Transactional(readOnly = true)
    public PaymentResponse getPaymentByOrderId(String orderId) {
        Optional<PaymentResponse> copy = readCache.get(orderId);
        if (copy.isPresent()) return copy.get();
        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new com.ticketing.payment.exception.PaymentNotFoundException(orderId));
        readCache.put(payment);
        return mapper.toResponse(payment);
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

    /** Writes down that a charge must be given back; a worker takes it from here at once. */
    private void requestRefund(Payment payment, String reason) {
        payment.setStatus(PaymentStatus.REFUND_REQUESTED);
        payment.setFailureReason(reason);
        payment.setChargeInDoubt(false);
        payment.setNextRetryAt(Instant.now());
        paymentRepository.save(payment);
        readCache.putAfterCommit(payment);
    }

    /** Ends a payment that never charged anyone: no money moved, nothing to refund. */
    private void failWithoutCharge(Payment payment, String reason) {
        payment.setStatus(PaymentStatus.FAILED);
        payment.setChargeInDoubt(false);
        payment.setFailureReason(reason);
        payment.setNextRetryAt(null);
        paymentRepository.save(payment);
        readCache.putAfterCommit(payment);
    }

    /** Ends a payment whose attempts all failed. The events go out via {@link #publishFailed}. */
    private void markFailed(Payment payment, String reason) {
        payment.setStatus(PaymentStatus.FAILED);
        payment.setChargeInDoubt(false);
        payment.setFailureReason(reason);
        payment.setNextRetryAt(null);
        payment.setAttemptCount(MAX_ATTEMPTS);
        paymentRepository.save(payment);
        readCache.putAfterCommit(payment);
        log.error("[PaymentService] Payment FAILED after {} attempts orderId={}",
                MAX_ATTEMPTS, payment.getOrderId());
    }

    /** Tells the saga, the DLQ and the admins that a payment failed after all its attempts. */
    private void publishFailed(String traceId, String sagaId, String orderId, String userId, String reason) {
        publisher.publishPaymentFailedDirect(traceId, sagaId, orderId, userId, reason, MAX_ATTEMPTS);
        publisher.publishPaymentDlqDirect(traceId, sagaId, orderId, userId, reason, MAX_ATTEMPTS);
        publisher.publishAdminNotificationDirect(traceId, sagaId, orderId, userId, reason);
    }

    /** Tells the saga that no charge will come because the ticket's hold ran out: it releases the ticket. */
    private void publishHoldExpired(ChargeJob job) {
        publisher.publishPaymentFailedDirect(job.traceId(), job.sagaId(), job.orderId(), job.userId(),
                HOLD_EXPIRED, job.attempt());
    }

    private static ChargeJob jobFor(Payment p) {
        return new ChargeJob(p.getId(), p.getOrderId(), p.getSagaId(), p.getTraceId(),
                p.getUserId(), p.getAmount(), p.getAttemptCount());
    }

    /** A charge step 1 decided to make or to ask about: what the next steps need, read while the row was locked. */
    private record ChargeJob(UUID paymentId, String orderId, String sagaId, String traceId,
                             String userId, BigDecimal amount, int attempt) {}

    /** A refund to give, read while the row was locked. */
    private record RefundJob(UUID paymentId, String orderId, String sagaId, String traceId,
                             String userId, BigDecimal amount, String reference, String reason) {}

    /**
     * Step 1's answer. {@code found}: a due payment was there. {@code gatewayCall}:
     * what to do next, outside the transaction, or null when step 1 already ended
     * the payment.
     */
    private record Taken(boolean found, Runnable gatewayCall) {
        static final Taken NONE_DUE = new Taken(false, null);
        static final Taken SETTLED  = new Taken(true, null);
        static Taken toCall(Runnable gatewayCall) { return new Taken(true, gatewayCall); }
    }
}
