package com.ticketing.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.common.events.PaymentCancelCommand;
import com.ticketing.common.events.PaymentChargeCommand;
import com.ticketing.payment.domain.model.Payment;
import com.ticketing.payment.domain.model.PaymentStatus;
import com.ticketing.payment.domain.repository.PaymentRepository;
import com.ticketing.payment.kafka.PaymentEventPublisher;
import com.ticketing.payment.mapper.PaymentMapper;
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
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The charge deadline and cancels, against a real Postgres (Flyway V1–V4).
 * The watchdog is driven by hand: {@code processNextDue()} is one watchdog worker
 * taking the next due payment (each test has only one). The gateway is a mock, so "was the card charged?" is simply
 * "was {@code gateway.charge} called?".
 *
 * <ul>
 *   <li>No charge attempt starts after the deadline (end of the ticket's hold):
 *       not a first one, not a retry. The payment fails and the saga is told.</li>
 *   <li>A cancel ends the payment whatever moment it lands at: before any
 *       charge, during a failing one, during a succeeding one (refund).</li>
 * </ul>
 */
@Testcontainers
@SpringBootTest(classes = PaymentChargeDeadlineTest.Persistence.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE)
class PaymentChargeDeadlineTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /** Only the persistence layer; ddl-auto=validate checks the entity against V4. */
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
    PaymentService         service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void wire() {
        paymentRepository.deleteAll();
        gateway = mock(ExternalPaymentGateway.class);
        publisher = mock(PaymentEventPublisher.class);
        service = new PaymentService(paymentRepository, gateway, publisher,
                mock(PaymentMapper.class), mock(RedisTemplate.class), new ObjectMapper(),
                new TransactionTemplate(transactionManager));
    }

    // ── The deadline ─────────────────────────────────────────────────────────

    @Test
    void noChargeOnceTheHoldHasEnded() {
        // The command reaches payment-service after the ticket's hold ended,
        // as when payment-service was too slow (the repro script freezes it).
        PaymentChargeCommand cmd = chargeWithDeadline(Instant.now().minusSeconds(1));
        service.processPayment(cmd);

        service.processNextDue();

        verifyNoInteractions(gateway);
        Payment after = paymentOf(cmd);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(after.getFailureReason()).isEqualTo("TICKET_HOLD_EXPIRED");
        assertThat(after.getNextRetryAt()).isNull();
        // The saga is told, so it releases the ticket and fails the order.
        verify(publisher).publishPaymentFailedDirect(cmd.getTraceId(), cmd.getSagaId(),
                cmd.getOrderId(), cmd.getUserId(), "TICKET_HOLD_EXPIRED", 0);
        verify(publisher, never()).publishPaymentSucceededDirect(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRetryDueAfterTheHoldHasEndedIsNotMade() {
        PaymentChargeCommand cmd = chargeWithDeadline(Instant.now().plusSeconds(120));
        service.processPayment(cmd);
        when(gateway.charge(anyString(), anyInt()))
                .thenThrow(new ExternalPaymentGateway.PaymentGatewayException("declined"));
        service.processNextDue();          // attempt 1 fails, retry in 5 s

        // Time passes: the retry is due, but the hold ended meanwhile.
        Payment waiting = paymentOf(cmd);
        waiting.setNextRetryAt(Instant.now().minusSeconds(1));
        waiting.setChargeDeadline(Instant.now().minusSeconds(1));
        paymentRepository.save(waiting);

        service.processNextDue();

        verify(gateway, times(1)).charge(anyString(), anyInt());   // attempt 2 never made
        Payment after = paymentOf(cmd);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(after.getFailureReason()).isEqualTo("TICKET_HOLD_EXPIRED");
        verify(publisher).publishPaymentFailedDirect(any(), any(), eq(cmd.getOrderId()), any(),
                eq("TICKET_HOLD_EXPIRED"), eq(1));
    }

    @Test
    void chargesWhileTheHoldLasts() {
        PaymentChargeCommand cmd = chargeWithDeadline(Instant.now().plusSeconds(120));
        service.processPayment(cmd);
        when(gateway.charge(anyString(), anyInt()))
                .thenReturn(new ExternalPaymentGateway.PaymentResult(true, "PAY-OK", null));

        service.processNextDue();

        assertThat(paymentOf(cmd).getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        verify(publisher).publishPaymentSucceededDirect(any(), any(), eq(cmd.getOrderId()), any(), any(), eq("PAY-OK"));
    }

    // ── Cancels ──────────────────────────────────────────────────────────────

    @Test
    void aCancelBeforeAnyChargeEndsThePayment() {
        PaymentChargeCommand cmd = chargeWithDeadline(Instant.now().plusSeconds(120));
        service.processPayment(cmd);

        service.cancelPayment(cancelOf(cmd));

        // Before the fix the watchdog's query no longer saw this row (status not
        // PENDING, next_retry_at nulled): it stayed CANCELLATION_REQUESTED for good.
        Payment cancelled = paymentOf(cmd);
        assertThat(cancelled.getStatus()).isEqualTo(PaymentStatus.CANCELLATION_REQUESTED);

        assertThat(service.processNextDue()).as("the watchdog found the cancelled payment").isTrue();
        assertThat(service.processNextDue()).as("and nothing is due after it").isFalse();

        verifyNoInteractions(gateway);
        Payment after = paymentOf(cmd);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(after.getFailureReason()).isEqualTo("CANCELLED_BEFORE_CHARGE");
        // The saga sent the cancel and has already compensated: nothing to tell it.
        verifyNoInteractions(publisher);
    }

    @Test
    void aCancelDuringAFailingChargeEndsThePayment() {
        PaymentChargeCommand cmd = chargeWithDeadline(Instant.now().plusSeconds(120));
        service.processPayment(cmd);
        // The cancel lands while the gateway call is in flight; then the call fails.
        when(gateway.charge(anyString(), anyInt())).thenAnswer(call -> {
            service.cancelPayment(cancelOf(cmd));
            throw new ExternalPaymentGateway.PaymentGatewayException("declined");
        });

        service.processNextDue();

        Payment after = paymentOf(cmd);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(after.getFailureReason()).isEqualTo("CANCELLED_BEFORE_CHARGE");
        verify(gateway, never()).refund(any(), any());
        verifyNoInteractions(publisher);
    }

    @Test
    void aCancelDuringASucceedingChargeIsRefunded() {
        PaymentChargeCommand cmd = chargeWithDeadline(Instant.now().plusSeconds(120));
        service.processPayment(cmd);
        when(gateway.charge(anyString(), anyInt())).thenAnswer(call -> {
            service.cancelPayment(cancelOf(cmd));
            return new ExternalPaymentGateway.PaymentResult(true, "PAY-LATE", null);
        });

        service.processNextDue();

        assertThat(paymentOf(cmd).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        verify(gateway).refund(cmd.getOrderId(), "PAY-LATE");
        verify(publisher).publishPaymentRefundedDirect(any(), any(), eq(cmd.getOrderId()), any(), any(),
                eq("PAY-LATE"), eq("CANCELLATION_REQUESTED_MID_FLIGHT"));
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static PaymentChargeCommand chargeWithDeadline(Instant deadline) {
        String orderId = UUID.randomUUID().toString();
        return new PaymentChargeCommand("trace-" + orderId, UUID.randomUUID().toString(),
                orderId, "user-" + orderId, UUID.randomUUID().toString(),
                new BigDecimal("100.00"), deadline);
    }

    private static PaymentCancelCommand cancelOf(PaymentChargeCommand cmd) {
        return new PaymentCancelCommand(cmd.getTraceId(), cmd.getSagaId(), cmd.getOrderId(), null);
    }

    private Payment paymentOf(PaymentChargeCommand cmd) {
        return paymentRepository.findByOrderId(cmd.getOrderId()).orElseThrow();
    }
}
