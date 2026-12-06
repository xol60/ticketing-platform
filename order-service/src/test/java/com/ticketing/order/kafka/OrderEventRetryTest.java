package com.ticketing.order.kafka;

import com.ticketing.common.events.DomainEvent;
import com.ticketing.common.events.OrderConfirmedEvent;
import com.ticketing.common.events.Topics;
import com.ticketing.order.config.KafkaConfig;
import com.ticketing.order.service.OrderService;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.transaction.CannotCreateTransactionException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;

/**
 * What order-service does when applying a saga outcome fails for a moment.
 *
 * <p>Seen in load run 7: at 100 orders/s the master pool was exhausted, so
 * {@code handleConfirmed} threw "Could not open JPA EntityManager for transaction"
 * for one order. The listener logged it and moved on; the next record's ack
 * committed past it, and the order stayed PENDING for good although the saga
 * had completed, the card was charged and the ticket was confirmed.
 *
 * <p>Here the real {@link KafkaConfig} and {@link OrderEventConsumer} run against
 * an embedded broker; {@link OrderService} is a mock that fails once for order A
 * the way the pool did. A and B share the topic's only partition, as two orders
 * can in production.
 *
 * <p>What must hold: an outcome that fails for a moment is applied when it is
 * tried again, before the outcomes behind it; one that keeps failing is given
 * up after the retry window, so the ones behind it are not held up for good.
 */
@EmbeddedKafka(partitions = 1, topics = Topics.ORDER_CONFIRMED)
class OrderEventRetryTest {

    @Configuration
    @EnableKafka
    @Import({KafkaConfig.class, OrderEventConsumer.class})
    static class Pod {
        @Bean
        OrderService orderService() {
            return mock(OrderService.class);
        }
    }

    @Test
    void aConfirmThatFailsForAMomentIsAppliedLaterAndBeforeTheNextOne(EmbeddedKafkaBroker broker) throws Exception {
        long first = endOffset(broker);                 // A's offset; B's is first + 1
        try (ConfigurableApplicationContext pod = startPod(broker)) {      // production retry settings
            awaitListening(broker);
            OrderService orders = pod.getBean(OrderService.class);
            String a = "order-A-" + UUID.randomUUID();
            String b = "order-B-" + UUID.randomUUID();
            // A: the pool is exhausted on the first try, fine on the next.
            doThrow(new CannotCreateTransactionException("Could not open JPA EntityManager for transaction"))
                    .doNothing()
                    .when(orders).handleConfirmed(argThat(e -> e != null && a.equals(e.getOrderId())));

            publish(pod, confirmed(a));
            publish(pod, confirmed(b));

            // Wait until B is applied, then a little more for any late retry of A.
            waitUntil(() -> calls(orders, b) >= 1, 30);
            waitUntil(() -> calls(orders, a) >= 2, 10);

            // The whole picture in one message. A committed offset of first + 2
            // means the group will never read A or B again.
            assertThat(calls(orders, a))
                    .as("handleConfirmed(A) calls: one that failed, then one that worked"
                            + " (handleConfirmed(B) calls: %d; committed offset: %s, A at %d, B at %d)",
                            calls(orders, b), committedOffset(broker), first, first + 1)
                    .isEqualTo(2);
            // In order: A's retry finished before B, as the partition's order says.
            InOrder order = inOrder(orders);
            order.verify(orders, org.mockito.Mockito.times(2)).handleConfirmed(argThat(e -> a.equals(e.getOrderId())));
            order.verify(orders).handleConfirmed(argThat(e -> b.equals(e.getOrderId())));
            // And the group's position is past both, so neither is read again on restart.
            assertThat(committedOffset(broker)).isEqualTo(first + 2);
        }
    }

    /**
     * The retry window, shortened here to about 1.5 s (in production about a
     * minute). An outcome that fails every time is tried throughout the window,
     * then given up; the outcome behind it is applied after that.
     */
    @Test
    void aConfirmThatKeepsFailingIsGivenUpAfterTheRetryWindowAndTheNextOneIsApplied(EmbeddedKafkaBroker broker)
            throws Exception {
        long first = endOffset(broker);
        try (ConfigurableApplicationContext pod = startPod(broker,
                "--order.outcome-retry.initial-ms=100",
                "--order.outcome-retry.max-interval-ms=400",
                "--order.outcome-retry.max-elapsed-ms=1500")) {
            awaitListening(broker);
            OrderService orders = pod.getBean(OrderService.class);
            String a = "order-A-" + UUID.randomUUID();
            String b = "order-B-" + UUID.randomUUID();
            // A: the DB keeps failing for longer than the window.
            doThrow(new CannotCreateTransactionException("Could not open JPA EntityManager for transaction"))
                    .when(orders).handleConfirmed(argThat(e -> e != null && a.equals(e.getOrderId())));

            publish(pod, confirmed(a));
            publish(pod, confirmed(b));

            waitUntil(() -> calls(orders, b) >= 1, 30);
            waitUntil(() -> committedOffsetOrZero(broker) >= first + 2, 10);

            // Pauses 100 + 200 + 400 + 400 + 400 ms: the first try and 5 more.
            assertThat(calls(orders, a)).as("handleConfirmed(A) calls within the window").isGreaterThanOrEqualTo(3);
            assertThat(calls(orders, b)).as("handleConfirmed(B) calls").isEqualTo(1);
            List<String> sequence = mockingDetails(orders).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("handleConfirmed"))
                    .map(i -> ((OrderConfirmedEvent) i.getArgument(0)).getOrderId())
                    .toList();
            assertThat(sequence.lastIndexOf(a)).as("A's last try came before B").isLessThan(sequence.indexOf(b));
            assertThat(committedOffset(broker)).as("committed past both").isEqualTo(first + 2);
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static OrderConfirmedEvent confirmed(String orderId) {
        return new OrderConfirmedEvent("trace-" + orderId, "saga-" + orderId, orderId, "user-1",
                "ticket-" + orderId, new BigDecimal("100.00"), "PAY-" + orderId);
    }

    private static long calls(OrderService orders, String orderId) {
        return mockingDetails(orders).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("handleConfirmed"))
                .filter(i -> orderId.equals(((OrderConfirmedEvent) i.getArgument(0)).getOrderId()))
                .count();
    }

    @SuppressWarnings("unchecked")
    private static void publish(ConfigurableApplicationContext pod, OrderConfirmedEvent event) throws Exception {
        KafkaTemplate<String, DomainEvent> template = pod.getBean(KafkaTemplate.class);
        template.send(Topics.ORDER_CONFIRMED, event.getOrderId(), event).get(10, SECONDS);
    }

    private static ConfigurableApplicationContext startPod(EmbeddedKafkaBroker broker, String... args) {
        String[] all = new String[args.length + 1];
        all[0] = "--spring.kafka.bootstrap-servers=" + broker.getBrokersAsString();
        System.arraycopy(args, 0, all, 1, args.length);
        return new SpringApplicationBuilder(Pod.class).web(WebApplicationType.NONE).run(all);
    }

    /** The offset the next record on the topic's only partition will get. */
    private static long endOffset(EmbeddedKafkaBroker broker) throws Exception {
        TopicPartition tp = new TopicPartition(Topics.ORDER_CONFIRMED, 0);
        try (Admin admin = admin(broker)) {
            return admin.listOffsets(Map.of(tp, OffsetSpec.latest())).all().get().get(tp).offset();
        }
    }

    private static long committedOffsetOrZero(EmbeddedKafkaBroker broker) {
        try {
            Long offset = committedOffset(broker);
            return offset == null ? 0 : offset;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Until group "order-service" owns the partition and has a position (reset=earliest commits none, so wait for assignment). */
    private static void awaitListening(EmbeddedKafkaBroker broker) throws Exception {
        try (Admin admin = admin(broker)) {
            waitUntil(() -> {
                try {
                    return admin.describeConsumerGroups(java.util.List.of("order-service")).all().get()
                            .get("order-service").members().stream()
                            .anyMatch(m -> m.assignment().topicPartitions()
                                    .contains(new TopicPartition(Topics.ORDER_CONFIRMED, 0)));
                } catch (Exception e) {
                    return false;
                }
            }, 30);
        }
    }

    private static Long committedOffset(EmbeddedKafkaBroker broker) throws Exception {
        try (Admin admin = admin(broker)) {
            Map<TopicPartition, OffsetAndMetadata> offsets =
                    admin.listConsumerGroupOffsets("order-service").partitionsToOffsetAndMetadata().get();
            OffsetAndMetadata o = offsets.get(new TopicPartition(Topics.ORDER_CONFIRMED, 0));
            return o == null ? null : o.offset();
        }
    }

    private static Admin admin(EmbeddedKafkaBroker broker) {
        return Admin.create(Map.<String, Object>of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()));
    }

    private static void waitUntil(BooleanSupplier condition, int seconds) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(seconds);
        while (!condition.getAsBoolean() && Instant.now().isBefore(deadline)) {
            Thread.sleep(50);
        }
    }
}
