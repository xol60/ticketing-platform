package com.ticketing.order.kafka;

import com.ticketing.common.events.DomainEvent;
import com.ticketing.common.events.TicketReleasedEvent;
import com.ticketing.common.events.TicketReservedEvent;
import com.ticketing.common.events.Topics;
import com.ticketing.order.config.CacheConfig;
import com.ticketing.order.config.KafkaConfig;
import com.ticketing.order.service.TicketStatusCache;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Layer 1 of the anti-oversell checks is a per-pod cache, fed by ticket events.
 * It only works if every pod hears every event. Two order-service pods run
 * here side by side against one Kafka broker, each with the real Kafka config,
 * the real {@link TicketStateConsumer} and its own {@link TicketStatusCache}.
 */
@EmbeddedKafka(partitions = TicketStateBroadcastTest.PARTITIONS,
               topics = {Topics.TICKET_RESERVED, Topics.TICKET_CONFIRMED, Topics.TICKET_RELEASED})
class TicketStateBroadcastTest {

    static final int PARTITIONS = 3;

    /** What one pod runs for layer 1. Redis is only used to drop intent locks: recorded, not run. */
    @Configuration
    @EnableKafka
    @Import({KafkaConfig.class, CacheConfig.class, TicketStatusCache.class, TicketStateConsumer.class})
    static class Pod {
        @Bean
        StringRedisTemplate redisTemplate() {
            return mock(StringRedisTemplate.class);
        }
    }

    /** A reserved ticket must be known as taken on every pod, whichever pod the buyer reaches. */
    @Test
    void everyPodLearnsThatATicketWasReserved(EmbeddedKafkaBroker broker) throws Exception {
        try (ConfigurableApplicationContext podA = startPod(broker);
             ConfigurableApplicationContext podB = startPod(broker)) {
            awaitListening(broker, Topics.TICKET_RESERVED, podA, podB);
            String ticketId = "ticket-" + UUID.randomUUID();

            publish(podA, Topics.TICKET_RESERVED, ticketId, new TicketReservedEvent(
                    "trace", "saga-1", ticketId, "order-1", "user-1", "event-1", new BigDecimal("100.00")));

            waitUntil(() -> knowsTaken(podA, ticketId) && knowsTaken(podB, ticketId));
            assertThat(knowsTaken(podA, ticketId)).as("pod A knows the ticket is taken").isTrue();
            assertThat(knowsTaken(podB, ticketId)).as("pod B knows the ticket is taken").isTrue();
        }
    }

    /**
     * A released ticket is buyable again. A pod that missed the release keeps
     * turning buyers away as "already sold" until its cache entry expires (~60 s).
     */
    @Test
    void everyPodForgetsAReleasedTicket(EmbeddedKafkaBroker broker) throws Exception {
        try (ConfigurableApplicationContext podA = startPod(broker);
             ConfigurableApplicationContext podB = startPod(broker)) {
            awaitListening(broker, Topics.TICKET_RELEASED, podA, podB);
            String ticketId = "ticket-" + UUID.randomUUID();
            podA.getBean(TicketStatusCache.class).markTaken(ticketId);       // both heard the reservation
            podB.getBean(TicketStatusCache.class).markTaken(ticketId);

            publish(podA, Topics.TICKET_RELEASED, ticketId, new TicketReleasedEvent(
                    "trace", "saga-1", ticketId, "order-1", "event-1", "PAYMENT_FAILED"));

            waitUntil(() -> !knowsTaken(podA, ticketId) && !knowsTaken(podB, ticketId));
            assertThat(knowsTaken(podA, ticketId)).as("pod A still thinks the ticket is taken").isFalse();
            assertThat(knowsTaken(podB, ticketId)).as("pod B still thinks the ticket is taken").isFalse();
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static ConfigurableApplicationContext startPod(EmbeddedKafkaBroker broker) {
        // A command-line argument, so it wins over application.yml's bootstrap-servers.
        return new SpringApplicationBuilder(Pod.class)
                .web(WebApplicationType.NONE)
                .run("--spring.kafka.bootstrap-servers=" + broker.getBrokersAsString());
    }

    /**
     * Wait until every consumer group reading {@code topic} is ready: all of its
     * partitions assigned, and a starting offset committed for each. Publishing
     * earlier could hit a pod still joining, and the test would then measure
     * start-up timing rather than the design.
     *
     * <p>The committed offset matters because the listeners start "from now on"
     * ({@code auto.offset.reset=latest}): a consumer fixes where "now" is just
     * after its partitions are assigned. Spring Kafka commits that position on
     * assignment when the reset is {@code latest}, so a committed offset means
     * the position is fixed and an event published from here on will be read.
     */
    private static void awaitListening(EmbeddedKafkaBroker broker, String topic,
                                       ConfigurableApplicationContext... pods) throws Exception {
        Instant deadline = Instant.now().plusSeconds(30);
        try (Admin admin = Admin.create(Map.<String, Object>of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()))) {
            while (!everyGroupReady(admin, topic, pods)) {
                if (Instant.now().isAfter(deadline)) {
                    throw new AssertionError("Consumers of " + topic
                            + " never got all partitions and a starting offset");
                }
                sleep(100);
            }
        }
    }

    private static boolean everyGroupReady(Admin admin, String topic, ConfigurableApplicationContext... pods)
            throws Exception {
        Map<String, Set<TopicPartition>> assignedByGroup = new HashMap<>();
        for (ConfigurableApplicationContext pod : pods) {
            for (MessageListenerContainer container :
                    pod.getBean(KafkaListenerEndpointRegistry.class).getListenerContainers()) {
                String[] topics = container.getContainerProperties().getTopics();
                if (topics == null || !Arrays.asList(topics).contains(topic)) {
                    continue;
                }
                Set<TopicPartition> assigned =
                        assignedByGroup.computeIfAbsent(container.getGroupId(), group -> new HashSet<>());
                Collection<TopicPartition> partitions = container.getAssignedPartitions();
                if (partitions != null) {
                    assigned.addAll(partitions);
                }
            }
        }
        if (assignedByGroup.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, Set<TopicPartition>> group : assignedByGroup.entrySet()) {
            if (group.getValue().size() != PARTITIONS) {
                return false;
            }
            long committed = admin.listConsumerGroupOffsets(group.getKey())
                    .partitionsToOffsetAndMetadata().get(5, SECONDS)
                    .keySet().stream()
                    .filter(partition -> partition.topic().equals(topic))
                    .count();
            if (committed != PARTITIONS) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static void publish(ConfigurableApplicationContext pod, String topic, String key, DomainEvent event)
            throws Exception {
        KafkaTemplate<String, DomainEvent> kafka = pod.getBean(KafkaTemplate.class);
        kafka.send(topic, key, event).get(10, SECONDS);
    }

    private static boolean knowsTaken(ConfigurableApplicationContext pod, String ticketId) {
        return pod.getBean(TicketStatusCache.class).isTaken(ticketId);
    }

    /** Wait up to 10 s for the condition; the caller's assertions then say what did not happen. */
    private static void waitUntil(BooleanSupplier condition) {
        Instant deadline = Instant.now().plusSeconds(10);
        while (!condition.getAsBoolean() && Instant.now().isBefore(deadline)) {
            sleep(100);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
