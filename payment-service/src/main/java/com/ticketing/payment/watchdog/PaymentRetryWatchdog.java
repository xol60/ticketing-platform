package com.ticketing.payment.watchdog;

import com.ticketing.payment.service.PaymentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Charges the payments that are due (PENDING) and finishes the cancels that are
 * due (CANCELLATION_REQUESTED) and the refunds we owe (REFUND_REQUESTED), off
 * the Kafka consumer threads.
 *
 * <h3>Why a watchdog instead of blocking in the consumer thread?</h3>
 * The previous design called {@code gateway.charge()} and {@code Thread.sleep()}
 * directly inside the Kafka consumer thread:
 * <ul>
 *   <li>The consumer thread was blocked for 1–7 seconds per failed payment.</li>
 *   <li>The entire Kafka partition was frozen — no other {@code PaymentCommand}
 *       (including {@code PaymentCancelCommand} for other orders) could be
 *       processed until the sleep finished.</li>
 * </ul>
 * Now the consumer only saves {@code Payment{PENDING, nextRetryAt=now}} and acks.
 *
 * <h3>Workers</h3>
 * {@code payment.watchdog.workers} threads start with the application and run
 * until it stops. Each one loops on its own:
 * <pre>
 *   take the oldest due payment nobody else holds, move it on   (PaymentService#processNextDue)
 *   nothing due?  sleep payment.watchdog.idle-poll-ms, then look again
 * </pre>
 * <ul>
 *   <li>No worker waits for another. An earlier version ran the workers in
 *       "runs" that ended only when all of them had found nothing due; a
 *       worker that found nothing left the run, and while payments kept
 *       arriving the run never ended, so under load it shrank to one worker.</li>
 *   <li>N payments in flight at once: while one worker waits on the gateway, the
 *       others keep going. The wait holds no DB connection, so N may exceed the
 *       pool (10 on master) when the gateway is slow; with an instant gateway the
 *       workers are mostly in the DB, so N near the pool size is the useful limit.</li>
 *   <li>Workers never take the same payment, in this pod or another: the row is
 *       locked with {@code FOR UPDATE SKIP LOCKED}, then leased (see
 *       {@link PaymentService#processNextDue}). So several pods can run this too.</li>
 *   <li>Idle cost: each idle worker runs one small indexed query per poll
 *       (8 workers at 200 ms: 40 a second). A due payment waits at most one poll.</li>
 * </ul>
 *
 * <p>{@link SmartLifecycle} with the default phase: the workers start after
 * every other bean is ready and stop before the DataSource and Kafka close.
 * A worker in the middle of a payment finishes it; one cut off anyway leaves a
 * lease that ends after 30 s, and the payment is taken again then.
 */
@Component
@Slf4j
public class PaymentRetryWatchdog implements SmartLifecycle {

    private final PaymentService paymentService;
    private final int            workerCount;
    private final long           idlePollMs;

    /** Payments moved (charged, rescheduled or ended) since start: for the activity log and tests. */
    private final AtomicLong moved = new AtomicLong();
    private long movedAtLastLog;

    private volatile boolean running;
    private ExecutorService  workers;

    public PaymentRetryWatchdog(PaymentService paymentService,
                                @Value("${payment.watchdog.workers:8}") int workerCount,
                                @Value("${payment.watchdog.idle-poll-ms:200}") long idlePollMs) {
        if (workerCount < 1) {
            throw new IllegalArgumentException("payment.watchdog.workers must be at least 1, was " + workerCount);
        }
        this.paymentService = paymentService;
        this.workerCount    = workerCount;
        this.idlePollMs     = idlePollMs;
    }

    @Override
    public synchronized void start() {
        if (running) return;
        running = true;
        AtomicInteger n = new AtomicInteger();
        workers = Executors.newFixedThreadPool(workerCount, task -> {
            Thread t = new Thread(task, "payment-worker-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        for (int i = 0; i < workerCount; i++) {
            workers.submit(this::work);
        }
        log.info("[PaymentRetryWatchdog] {} workers started, idle poll {} ms", workerCount, idlePollMs);
    }

    @Override
    public synchronized void stop() {
        if (!running) return;
        running = false;              // each worker ends after its current payment
        workers.shutdown();
        try {
            if (!workers.awaitTermination(10, TimeUnit.SECONDS)) {
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("[PaymentRetryWatchdog] workers stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Total payments moved since start. */
    public long moved() {
        return moved.get();
    }

    /** One line every 10 s while there is work: how fast the workers go. */
    @Scheduled(fixedRate = 10_000)
    public void logActivity() {
        long now = moved.get();
        long delta = now - movedAtLastLog;
        movedAtLastLog = now;
        if (delta > 0) {
            log.info("[PaymentRetryWatchdog] {} payment(s) moved in the last 10 s by {} workers",
                    delta, workerCount);
        }
    }

    private void work() {
        while (running) {
            try {
                if (paymentService.processNextDue()) {
                    moved.incrementAndGet();
                    continue;                     // more may be due: look again at once
                }
            } catch (Exception ex) {
                // E.g. the DB is down. Pause like an idle poll instead of spinning on
                // the error. A payment this worker had leased is taken again when
                // its lease ends, so it is not lost.
                log.error("[PaymentRetryWatchdog] Unexpected error, pausing {} ms: {}",
                        idlePollMs, ex.getMessage(), ex);
            }
            if (!pause()) return;
        }
    }

    /** @return false if the worker was interrupted (application stopping) */
    private boolean pause() {
        try {
            Thread.sleep(idlePollMs);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
