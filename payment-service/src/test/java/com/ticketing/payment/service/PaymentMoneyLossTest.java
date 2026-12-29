package com.ticketing.payment.service;

import com.ticketing.common.events.DomainEvent;
import com.ticketing.common.events.PaymentCancelCommand;
import com.ticketing.common.events.PaymentChargeCommand;
import com.ticketing.payment.domain.model.Payment;
import com.ticketing.payment.domain.model.PaymentStatus;
import com.ticketing.payment.domain.repository.PaymentRepository;
import com.ticketing.payment.kafka.PaymentCommandConsumer;
import com.ticketing.payment.kafka.PaymentEventPublisher;
import com.ticketing.payment.mapper.PaymentMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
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
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What happens to the buyer's money when something breaks between the gateway
 * and our database. The two cannot commit together, so each test breaks one of
 * them at the worst moment, lets the service recover as far as it can, and then
 * asks the {@link Bank} how much it really holds.
 *
 * <p>Two rules must hold whatever breaks: one order is never charged twice, and
 * an order that ends without a ticket holds no money.
 */
@Testcontainers
@SpringBootTest(classes = PaymentMoneyLossTest.Persistence.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE)
class PaymentMoneyLossTest {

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

    static final String ORDER = "order-1";

    @Autowired PaymentRepository          paymentRepository;
    @Autowired PlatformTransactionManager transactionManager;

    Bank                  bank;
    BreakableTransactions transactions;
    PaymentEventPublisher publisher;
    PaymentService        service;

    @BeforeEach
    void wire() {
        paymentRepository.deleteAll();
        bank         = new Bank();
        transactions = new BreakableTransactions(transactionManager);
        publisher    = mock(PaymentEventPublisher.class);
        service      = new PaymentService(paymentRepository, bank, publisher,
                mock(PaymentMapper.class), mock(PaymentReadCache.class), transactions);
    }

    // ── Nothing breaks: shows that the bank below counts correctly ───────────

    @Test
    void aNormalCancelGivesTheMoneyBack() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        runWorkers();
        assertThat(bank.chargesHeld()).isEqualTo(1);

        receive(cancelCommand());
        runWorkers();

        assertThat(status()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(bank.chargesHeld()).isZero();
        verify(publisher).publishPaymentRefundedDirect(any(), any(), eq(ORDER), any(), any(), any(), eq("SAGA_CANCEL"));
    }

    // ── Defect 1: the charge went through, but we did not get to write it down ──

    @Test
    void aChargeWeCouldNotRecordIsNotMadeAgain() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.afterNextCharge = transactions::breakNext;     // charged, then the database is gone

        runWorkers();

        assertThat(status()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(bank.chargesHeld()).as("charges the buyer paid for one ticket").isEqualTo(1);
        verify(publisher, times(1)).publishPaymentSucceededDirect(any(), any(), eq(ORDER), any(), any(), any());
    }

    @Test
    void aChargeWhoseAnswerWasLostIsNotMadeAgain() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.afterNextCharge = this::connectionDrops;

        runWorkers();

        assertThat(status()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(bank.chargesHeld()).as("charges the buyer paid for one ticket").isEqualTo(1);
        verify(publisher, times(1)).publishPaymentSucceededDirect(any(), any(), eq(ORDER), any(), any(), any());
    }

    /**
     * The hold ends before the payment is looked at again, so nobody asks the
     * gateway to charge a second time. An idempotency key alone does not cover this one.
     */
    @Test
    void aPaymentThatEndsWithoutATicketHoldsNoMoney() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.afterNextCharge = () -> {
            transactions.breakNext();
            holdEnds();
        };

        runWorkers();

        assertThat(status()).isIn(PaymentStatus.FAILED, PaymentStatus.REFUNDED);
        assertThat(bank.chargesHeld()).as("charges kept for an order without a ticket").isZero();
        // The saga is told, so it releases the ticket and fails the order.
        verify(publisher).publishPaymentFailedDirect(any(), any(), eq(ORDER), any(), eq("TICKET_HOLD_EXPIRED"), anyInt());
    }

    @Test
    void aCancelAfterALostAnswerGivesTheMoneyBack() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.afterNextCharge = this::connectionDrops;
        service.processNextDue();

        receive(cancelCommand());
        runWorkers();

        assertThat(bank.chargesHeld()).as("charges kept although the payment is " + status()).isZero();
        // The saga cancelled and has already compensated: a failure would only confuse it.
        verify(publisher, never()).publishPaymentFailedDirect(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void aChargeThatNeverReachedTheBankIsNotRefunded() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.requestsToLose = 1;
        service.processNextDue();

        receive(cancelCommand());
        runWorkers();

        assertThat(status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(bank.refunds).isEmpty();
    }

    /** While the bank cannot be asked, "not charged" would be a guess. */
    @Test
    void aPaymentInDoubtStaysOpenUntilTheBankAnswers() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.afterNextCharge = this::connectionDrops;
        service.processNextDue();
        assertThat(paymentRepository.findByOrderId(ORDER).orElseThrow().getNextRetryAt())
                .as("asked again soon, not only when the 30 s lease ends: the ticket is on hold")
                .isBefore(Instant.now().plusSeconds(6));
        receive(cancelCommand());

        bank.unreachable = true;
        for (int i = 0; i < 5; i++) {
            makeDue();
            service.processNextDue();
        }
        assertThat(status()).isEqualTo(PaymentStatus.CANCELLATION_REQUESTED);

        bank.unreachable = false;
        runWorkers();
        assertThat(status()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(bank.chargesHeld()).isZero();
    }

    /** The first worker's call outlasts its lease, so a second worker takes the row meanwhile. */
    @Test
    void aCallThatOutlastsItsLeaseChangesNothingAfterwards() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.afterNextCharge = () -> {
            runWorkers();                   // the second worker charges and records it
            receive(cancelCommand());
            runWorkers();                   // and the saga even has it refunded
        };

        service.processNextDue();           // only now does the first call return

        assertThat(status()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(bank.chargesHeld()).isZero();
        verify(publisher, times(1)).publishPaymentSucceededDirect(any(), any(), eq(ORDER), any(), any(), any());
    }

    /** A declined card is an answer, so the next attempt is a charge of its own. */
    @Test
    void aDeclinedCardIsTriedAgainUnderANewNumber() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.chargesToDecline = 1;

        runWorkers();

        assertThat(status()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(paymentRepository.findByOrderId(ORDER).orElseThrow().getAttemptCount()).isEqualTo(2);
        assertThat(bank.chargesHeld()).isEqualTo(1);
    }

    // ── Defect 2: we wrote REFUNDED down, but the refund did not go through ──

    @Test
    void aRefundThatFailedIsTriedAgain() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        runWorkers();
        bank.refundsToRefuse = 1;

        receive(cancelCommand());
        receive(cancelCommand());       // even a second cancel from the saga
        runWorkers();

        assertThat(bank.chargesHeld()).as("charges kept although the payment is " + status()).isZero();
    }

    @Test
    void aRefundThatFailedAfterACancelMidFlightIsTriedAgain() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        bank.refundsToRefuse = 1;
        bank.afterNextCharge = () -> receive(cancelCommand());   // the cancel lands during the call

        runWorkers();

        assertThat(bank.chargesHeld()).as("charges kept although the payment is " + status()).isZero();
    }

    @Test
    void aRefundWeCouldNotRecordIsGivenOnce() {
        service.processPayment(chargeCommand(Instant.now().plusSeconds(120)));
        runWorkers();
        receive(cancelCommand());
        bank.afterNextRefund = transactions::breakNext;     // refunded, then the database is gone

        runWorkers();

        assertThat(status()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(bank.refunds).as("refunds the bank paid out").hasSize(1);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private void connectionDrops() {
        throw new ExternalPaymentGateway.PaymentGatewayException("Read timed out");
    }

    /** Runs a worker until it has nothing left to do, skipping every wait in between. */
    private void runWorkers() {
        for (int step = 0; step < 20; step++) {
            makeDue();
            try {
                if (!service.processNextDue()) return;
            } catch (RuntimeException ex) {
                // PaymentRetryWatchdog logs the error and looks for work again.
            }
        }
        throw new AssertionError("still work to do after 20 steps");
    }

    /** As if the lease or the backoff had just ended. */
    private void makeDue() {
        paymentRepository.findByOrderId(ORDER).filter(p -> p.getNextRetryAt() != null).ifPresent(p -> {
            p.setNextRetryAt(Instant.now().minusSeconds(1));
            paymentRepository.save(p);
        });
    }

    private void holdEnds() {
        Payment p = paymentRepository.findByOrderId(ORDER).orElseThrow();
        p.setChargeDeadline(Instant.now().minusSeconds(1));
        paymentRepository.save(p);
    }

    /** Delivers a command the way Kafka does. The consumer always acks, so it never comes back. */
    private void receive(DomainEvent command) {
        Acknowledgment ack = mock(Acknowledgment.class);
        new PaymentCommandConsumer(service)
                .onPaymentCommand(new ConsumerRecord<>("payment.cmd", 0, 0, ORDER, command), ack);
        verify(ack).acknowledge();
    }

    private PaymentStatus status() {
        return paymentRepository.findByOrderId(ORDER).orElseThrow().getStatus();
    }

    private static PaymentChargeCommand chargeCommand(Instant deadline) {
        return new PaymentChargeCommand("trace-1", "saga-1", ORDER, "user-1", "ticket-1",
                new BigDecimal("100.00"), deadline);
    }

    private PaymentCancelCommand cancelCommand() {
        String reference = paymentRepository.findByOrderId(ORDER).orElseThrow().getPaymentReference();
        return new PaymentCancelCommand("trace-1", "saga-1", ORDER, reference);
    }

    /**
     * A gateway that remembers the money it holds. As the contract asks, it answers
     * a repeated (order, attempt) with the first answer and refunds a charge once.
     */
    static class Bank implements ExternalPaymentGateway {
        private final Map<String, PaymentResult> answers = new HashMap<>();
        private final Set<String> held = new HashSet<>();
        final List<String> refunds = new ArrayList<>();
        /** Each runs once, after the money has moved and before the caller gets the answer. */
        Runnable afterNextCharge = () -> { };
        Runnable afterNextRefund = () -> { };
        int chargesToDecline;
        int requestsToLose;
        int refundsToRefuse;
        boolean unreachable;

        @Override
        public PaymentResult charge(String orderId, int attempt) {
            if (unreachable || requestsToLose-- > 0) throw new PaymentGatewayException("Connection refused");
            PaymentResult answer = answers.computeIfAbsent(orderId + ":" + attempt, key -> {
                if (chargesToDecline-- > 0) return PaymentResult.declined("Insufficient funds");
                String reference = "PAY-" + UUID.randomUUID();
                held.add(reference);
                return PaymentResult.charged(reference);
            });
            Runnable then = afterNextCharge;
            afterNextCharge = () -> { };
            then.run();
            return answer;
        }

        @Override
        public Optional<PaymentResult> find(String orderId, int attempt) {
            if (unreachable) throw new PaymentGatewayException("Connection refused");
            return Optional.ofNullable(answers.get(orderId + ":" + attempt));
        }

        @Override
        public void refund(String orderId, String reference) {
            if (unreachable || refundsToRefuse-- > 0) throw new PaymentGatewayException("Gateway unavailable");
            if (held.remove(reference)) refunds.add(reference);
            Runnable then = afterNextRefund;
            afterNextRefund = () -> { };
            then.run();
        }

        int chargesHeld() {
            return held.size();
        }
    }

    /** Real transactions, except the next one after {@link #breakNext}: the database is unreachable. */
    static class BreakableTransactions extends TransactionTemplate {
        private boolean broken;

        BreakableTransactions(PlatformTransactionManager manager) {
            super(manager);
        }

        void breakNext() {
            broken = true;
        }

        @Override
        public <T> T execute(TransactionCallback<T> body) {
            if (broken) {
                broken = false;
                throw new CannotCreateTransactionException("Connection refused");
            }
            return super.execute(body);
        }
    }
}
