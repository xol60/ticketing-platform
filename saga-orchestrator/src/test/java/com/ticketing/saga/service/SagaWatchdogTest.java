package com.ticketing.saga.service;

import com.ticketing.saga.client.PaymentStatusClient;
import com.ticketing.saga.client.PaymentStatusClient.PaymentView;
import com.ticketing.saga.kafka.SagaCommandPublisher;
import com.ticketing.saga.model.SagaState;
import com.ticketing.saga.model.SagaStatus;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The saga's two scheduled jobs for sagas that stopped hearing back:
 * the payment reconcile (every 10 s, PRICING_LOCKED sagas waiting over 30 s)
 * and the stuck-saga watchdog (every 60 s, any saga idle over 5 minutes).
 */
@ExtendWith(MockitoExtension.class)
class SagaWatchdogTest {

    private static final String SAGA_ID   = "saga-001";
    private static final String ORDER_ID  = "order-001";
    private static final String TICKET_ID = "ticket-001";

    @Mock SagaStateStore       stateStore;
    @Mock SagaCommandPublisher publisher;
    @Mock PaymentStatusClient  payments;

    @InjectMocks SagaOrchestrator orchestrator;

    @Nested
    class StuckSagaWatchdog {

        /** PaymentSucceeded / PaymentFailed never arrived: the payment may have charged. */
        @Test
        void aStuckSagaWithThePaymentInFlightCancelsThePayment() {
            SagaState state = idleFor(360, SagaStatus.PRICING_LOCKED);

            orchestrator.watchdogScanForStuckSagas();

            assertThat(state.getStatus()).isEqualTo(SagaStatus.FAILED);
            verify(publisher).sendPaymentCancelCommand(any(), eq(SAGA_ID), eq(ORDER_ID), isNull());
        }

        /** Charged, then TicketConfirmed never arrived: the charge must be refunded. */
        @Test
        void aStuckSagaWithThePaymentChargedRefundsIt() {
            SagaState state = idleFor(360, SagaStatus.PAYMENT_CHARGED);
            state.setPaymentReference("PAY-1");

            orchestrator.watchdogScanForStuckSagas();

            assertThat(state.getStatus()).isEqualTo(SagaStatus.FAILED);
            verify(publisher).sendPaymentCancelCommand(any(), eq(SAGA_ID), eq(ORDER_ID), eq("PAY-1"));
        }
    }

    @Nested
    class PaymentReconcile {

        /** payment.succeeded was lost: the saga goes on to confirm the ticket. */
        @Test
        void aChargedPaymentWhoseEventWasLostConfirmsTheTicket() {
            SagaState state = idleFor(40, SagaStatus.PRICING_LOCKED);
            when(payments.find(ORDER_ID)).thenReturn(Optional.of(payment("SUCCESS", "PAY-1", null)));

            orchestrator.reconcilePayments();

            assertThat(state.getStatus()).isEqualTo(SagaStatus.PAYMENT_CHARGED);
            assertThat(state.getPaymentReference()).isEqualTo("PAY-1");
            verify(publisher).sendTicketConfirmCommand(any(), eq(SAGA_ID), eq(TICKET_ID), eq(ORDER_ID));
            verify(publisher, never()).sendPaymentCancelCommand(any(), any(), any(), any());
        }

        /** payment.failed was lost: the saga fails the order; nothing to refund. */
        @Test
        void aFailedPaymentWhoseEventWasLostFailsTheOrder() {
            SagaState state = idleFor(40, SagaStatus.PRICING_LOCKED);
            when(payments.find(ORDER_ID)).thenReturn(Optional.of(payment("FAILED", null, "Card declined")));

            orchestrator.reconcilePayments();

            assertThat(state.getStatus()).isEqualTo(SagaStatus.FAILED);
            assertThat(state.getFailureReason()).isEqualTo("Card declined");
            verify(publisher).sendTicketReleaseCommand(any(), eq(SAGA_ID), eq(TICKET_ID), eq(ORDER_ID), any());
            verify(publisher).publishOrderFailed(any(), eq(SAGA_ID), eq(ORDER_ID), any(), eq(TICKET_ID), any());
            verify(publisher, never()).sendPaymentCancelCommand(any(), any(), any(), any());
        }

        /** Still retrying, or payment-service unknown / unreachable: wait for the next tick. */
        @Test
        void aPaymentStillInProgressOrUnknownLeavesTheSagaWaiting() {
            SagaState state = idleFor(40, SagaStatus.PRICING_LOCKED);
            when(payments.find(ORDER_ID))
                    .thenReturn(Optional.of(payment("PENDING", null, null)))
                    .thenReturn(Optional.empty());

            orchestrator.reconcilePayments();
            orchestrator.reconcilePayments();

            assertThat(state.getStatus()).isEqualTo(SagaStatus.PRICING_LOCKED);
            verifyNoInteractions(publisher);
        }

        /** Within 30 s the event may still be on its way: payment-service is not asked. */
        @Test
        void aSagaWaitingLessThan30SecondsIsNotAsked() {
            idleFor(10, SagaStatus.PRICING_LOCKED);

            orchestrator.reconcilePayments();

            verifyNoInteractions(payments);
        }
    }

    private static PaymentView payment(String status, String reference, String failureReason) {
        return new PaymentView(status, reference, failureReason, 1, new BigDecimal("99.00"));
    }

    /**
     * A saga last updated {@code seconds} ago. load() returns what save() stored,
     * as the real store does (Redis, then Postgres): here the same object.
     */
    private SagaState idleFor(long seconds, SagaStatus status) {
        SagaState state = new SagaState();
        state.setSagaId(SAGA_ID);
        state.setOrderId(ORDER_ID);
        state.setUserId("user-001");
        state.setTicketId(TICKET_ID);
        state.setEventId("event-001");
        state.setUserPrice(new BigDecimal("99.00"));
        state.setStatus(status);
        state.setCurrentStep(status.name());
        state.setLastUpdatedAt(Instant.now().minusSeconds(seconds));
        when(stateStore.scanStaleSagas(any())).thenReturn(List.of(state));
        lenient().when(stateStore.load(SAGA_ID)).thenReturn(state);
        return state;
    }
}
