package com.ticketing.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.common.events.PaymentChargeCommand;
import com.ticketing.payment.domain.model.Payment;
import com.ticketing.payment.domain.model.PaymentStatus;
import com.ticketing.payment.domain.repository.PaymentRepository;
import com.ticketing.payment.kafka.PaymentEventPublisher;
import com.ticketing.payment.mapper.PaymentMapper;
import com.ticketing.payment.watchdog.PaymentRetryWatchdog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Several watchdog workers, and two pods, charging at the same time against a
 * real Postgres. What must hold: every due payment is charged, and none twice;
 * and all the workers keep working while payments keep arriving.
 *
 * <p>The gateway is a mock that takes {@value #GATEWAY_MS} ms per call and counts
 * calls per order and how many are in flight at once. "Two pods" are two
 * watchdogs, each with its own {@link PaymentService} and workers, sharing only
 * the database, which is all two real pods share.
 */
@Testcontainers
@SpringBootTest(classes = PaymentWatchdogConcurrencyTest.Persistence.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE)
class PaymentWatchdogConcurrencyTest {

    static final int  PAYMENTS          = 200;
    static final int  WORKERS_PER_POD   = 4;
    static final long GATEWAY_MS        = 20;
    static final long IDLE_POLL_MS      = 50;

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Configuration
    @ImportAutoConfiguration({
            DataSourceAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            TransactionAutoConfiguration.class})
    @EntityScan(basePackageClasses = Payment.class)
    @EnableJpaRepositories(basePackageClasses = PaymentRepository.class)
    static class Persistence {
    }

    @Autowired PaymentRepository          paymentRepository;
    @Autowired PlatformTransactionManager transactionManager;

    ExternalPaymentGateway gateway;
    PaymentEventPublisher  publisher;

    /** Gateway calls per order id: must end at exactly 1 for each. */
    final Map<String, AtomicInteger> chargesPerOrder = new ConcurrentHashMap<>();
    final AtomicInteger inFlight    = new AtomicInteger();
    final AtomicInteger maxInFlight = new AtomicInteger();
    /** From this System.nanoTime() on, also track the peak in maxInFlightLate (0 = not yet). */
    final AtomicLong    lateFrom        = new AtomicLong();
    final AtomicInteger maxInFlightLate = new AtomicInteger();

    @BeforeEach
    void wire() {
        paymentRepository.deleteAll();
        chargesPerOrder.clear();
        inFlight.set(0);
        maxInFlight.set(0);
        lateFrom.set(0);
        maxInFlightLate.set(0);
        gateway = mock(ExternalPaymentGateway.class);
        publisher = mock(PaymentEventPublisher.class);
        when(gateway.charge(anyString(), anyInt())).thenAnswer(call -> {
            String orderId = call.getArgument(0);
            chargesPerOrder.computeIfAbsent(orderId, k -> new AtomicInteger()).incrementAndGet();
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            long late = lateFrom.get();
            if (late != 0 && System.nanoTime() >= late) {
                maxInFlightLate.accumulateAndGet(now, Math::max);
            }
            try {
                Thread.sleep(GATEWAY_MS);
            } finally {
                inFlight.decrementAndGet();
            }
            return new ExternalPaymentGateway.PaymentResult(true, "PAY-" + orderId, null);
        });
    }

    @Test
    void twoPodsChargeEveryPaymentExactlyOnce() {
        PaymentService first = newService();
        for (int i = 0; i < PAYMENTS; i++) first.processPayment(charge());
        PaymentRetryWatchdog podA = new PaymentRetryWatchdog(first, WORKERS_PER_POD, IDLE_POLL_MS);
        PaymentRetryWatchdog podB = new PaymentRetryWatchdog(newService(), WORKERS_PER_POD, IDLE_POLL_MS);

        podA.start();
        podB.start();
        try {
            awaitCharged(PAYMENTS, Duration.ofSeconds(20));
        } finally {
            podA.stop();
            podB.stop();
        }

        assertThat(podA.moved() + podB.moved()).isEqualTo(PAYMENTS);
        assertThat(podA.moved()).as("pod A took a share").isPositive();
        assertThat(podB.moved()).as("pod B took a share").isPositive();

        // Every order charged, and none twice.
        assertThat(chargesPerOrder).hasSize(PAYMENTS);
        assertThat(chargesPerOrder.values()).allSatisfy(n -> assertThat(n.get()).isEqualTo(1));
        assertThat(paymentRepository.findAll())
                .extracting(Payment::getStatus).containsOnly(PaymentStatus.SUCCESS);
        verify(publisher, times(PAYMENTS)).publishPaymentSucceededDirect(any(), any(), any(), any(), any(), any());

        // And they really ran side by side: more calls in flight than one pod has workers.
        assertThat(maxInFlight.get()).isGreaterThan(WORKERS_PER_POD);
    }

    /**
     * The shape of a real ramp: payments trickle in (workers often find nothing
     * due and go idle), then arrive faster than one worker can charge them.
     * A worker that found nothing due must come back: an earlier version let it
     * leave for good while another worker still had work, and under load the
     * pod shrank to that one worker (load run 5: 1 of 8 for 100 s).
     */
    @Test
    void allWorkersKeepUpWhilePaymentsKeepArriving() {
        PaymentService service = newService();
        PaymentRetryWatchdog pod = new PaymentRetryWatchdog(service, WORKERS_PER_POD, IDLE_POLL_MS);
        pod.start();
        try {
            // Trickle: 30/s for 1 s. One worker keeps up; the others go idle.
            arrive(service, 30, 30);
            // Rush: 120/s for 2 s. One worker does at most 1000 / GATEWAY_MS = 50/s,
            // less with its DB work; four do well over 120/s.
            lateFrom.set(System.nanoTime() + 1_000_000_000L);     // the rush's second half
            arrive(service, 120, 240);
            // One worker alone would still have well over 100 to go here (> 2 s).
            awaitCharged(270, Duration.ofSeconds(2));
        } finally {
            pod.stop();
        }

        assertThat(maxInFlightLate.get())
                .as("gateway calls in flight at once in the rush's second half")
                .isGreaterThanOrEqualTo(WORKERS_PER_POD - 1);
        assertThat(chargesPerOrder).hasSize(270);
        assertThat(chargesPerOrder.values()).allSatisfy(n -> assertThat(n.get()).isEqualTo(1));
    }

    @Test
    void aPaymentInFlightIsNotTakenAgain() {
        PaymentService service = newService();
        service.processPayment(charge());
        AtomicInteger takenDuringTheCall = new AtomicInteger(-1);
        when(gateway.charge(anyString(), anyInt())).thenAnswer(call -> {
            // While this call is at the gateway, another worker looks for work:
            // the row is leased (next_retry_at 30 s ahead), so it is not due.
            takenDuringTheCall.set(newService().processNextDue() ? 1 : 0);
            return new ExternalPaymentGateway.PaymentResult(true, "PAY-1", null);
        });

        assertThat(service.processNextDue()).isTrue();

        assertThat(takenDuringTheCall.get()).as("another worker took the payment in flight").isZero();
        verify(gateway, times(1)).charge(anyString(), anyInt());
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** Places {@code count} charge commands at {@code perSecond}, as the Kafka consumer would. */
    private static void arrive(PaymentService service, int perSecond, int count) {
        long interval = 1_000_000_000L / perSecond;
        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            long wait = start + i * interval - System.nanoTime();
            if (wait > 0) LockSupport.parkNanos(wait);
            service.processPayment(charge());
        }
    }

    /** Waits until {@code count} payments are SUCCESS; fails if that takes longer than {@code limit}. */
    private void awaitCharged(long count, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        long charged;
        while ((charged = paymentRepository.findByStatus(PaymentStatus.SUCCESS, PageRequest.of(0, 1))
                .getTotalElements()) < count) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(charged + " of " + count + " payments charged after " + limit);
            }
            LockSupport.parkNanos(20_000_000L);
        }
    }

    @SuppressWarnings("unchecked")
    private PaymentService newService() {
        return new PaymentService(paymentRepository, gateway, publisher,
                mock(PaymentMapper.class), mock(RedisTemplate.class), new ObjectMapper(),
                new TransactionTemplate(transactionManager));
    }

    private static PaymentChargeCommand charge() {
        String orderId = UUID.randomUUID().toString();
        return new PaymentChargeCommand("trace-" + orderId, UUID.randomUUID().toString(),
                orderId, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                new BigDecimal("100.00"), Instant.now().plusSeconds(120));
    }
}
