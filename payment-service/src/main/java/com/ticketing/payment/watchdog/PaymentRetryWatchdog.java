package com.ticketing.payment.watchdog;

import com.ticketing.payment.service.PaymentService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * Charges the payments that are due (PENDING) and finishes the cancels that are
 * due (CANCELLATION_REQUESTED), off the Kafka consumer threads.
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
 * Every 2 s (after the previous run ended) this starts {@code payment.watchdog.workers}
 * workers. Each calls {@link PaymentService#processNextDue} in a loop: take the
 * oldest due payment nobody else holds, move it on, take the next. A worker stops
 * when nothing is due, and the run ends when all have stopped.
 * <ul>
 *   <li>No sleeping while work is waiting: under load a run lasts as long as
 *       payments keep coming due. Before, one thread did at most 50 per tick and
 *       then slept 2 s, about 20 a second.</li>
 *   <li>N payments in flight at once: while one worker waits on the gateway, the
 *       others keep going. The wait holds no DB connection, so N may exceed the
 *       pool (10 on master) when the gateway is slow; with an instant gateway the
 *       workers are mostly in the DB, so N near the pool size is the useful limit.</li>
 *   <li>Workers never take the same payment, in this pod or another: the row is
 *       locked with {@code FOR UPDATE SKIP LOCKED}, then leased (see
 *       {@link PaymentService#processNextDue}). So several pods can run this too.</li>
 * </ul>
 */
@Component
@Slf4j
public class PaymentRetryWatchdog {

    private final PaymentService  paymentService;
    private final int             workerCount;
    private final ExecutorService workers;

    public PaymentRetryWatchdog(PaymentService paymentService,
                                @Value("${payment.watchdog.workers:8}") int workerCount) {
        if (workerCount < 1) {
            throw new IllegalArgumentException("payment.watchdog.workers must be at least 1, was " + workerCount);
        }
        this.paymentService = paymentService;
        this.workerCount    = workerCount;
        AtomicInteger n = new AtomicInteger();
        this.workers = Executors.newFixedThreadPool(workerCount, task -> {
            Thread t = new Thread(task, "payment-worker-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * {@code fixedDelay} (not {@code fixedRate}): the next run starts 2 s
     * <em>after</em> this one ends, so runs never overlap. This is the only
     * scheduled task in payment-service, so a long run delays nothing else.
     */
    @Scheduled(fixedDelay = 2_000)
    public void retryDuePayments() {
        long started = System.nanoTime();
        int moved = runWorkers();
        if (moved > 0) {
            log.info("[PaymentRetryWatchdog] {} payment(s) moved by {} workers in {} ms",
                    moved, workerCount, (System.nanoTime() - started) / 1_000_000);
        }
    }

    /**
     * Starts every worker and waits until all of them found nothing due.
     * @return how many payments the workers moved (charged, rescheduled or ended)
     */
    public int runWorkers() {
        List<CompletableFuture<Integer>> runs = IntStream.range(0, workerCount)
                .mapToObj(i -> CompletableFuture.supplyAsync(this::workUntilNoneDue, workers))
                .toList();
        return runs.stream().mapToInt(CompletableFuture::join).sum();
    }

    private int workUntilNoneDue() {
        int moved = 0;
        try {
            while (paymentService.processNextDue()) {
                moved++;
            }
        } catch (Exception ex) {
            // This worker stops until the next run; the others go on. A payment it
            // had leased becomes due again when the lease ends, so it is not lost.
            log.error("[PaymentRetryWatchdog] Worker stopped on an unexpected error: {}", ex.getMessage(), ex);
        }
        return moved;
    }

    @PreDestroy
    void stopWorkers() {
        workers.shutdown();
    }
}
