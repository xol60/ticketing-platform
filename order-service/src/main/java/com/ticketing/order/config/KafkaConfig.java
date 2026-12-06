package com.ticketing.order.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ticketing.common.events.DomainEvent;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.*;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.util.backoff.ExponentialBackOff;

import java.util.HashMap;
import java.util.Map;

@Slf4j
@Configuration
public class KafkaConfig {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Bean
    public ObjectMapper kafkaObjectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Bean
    public ProducerFactory<String, DomainEvent> producerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.RETRIES_CONFIG, 3);
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        // Batch messages for up to 5 ms before sending — improves throughput under burst load
        // while adding negligible latency relative to the ~200 ms end-to-end saga duration.
        props.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, 32_768);       // 32 KB batch
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "snappy");
        props.put(JsonSerializer.ADD_TYPE_INFO_HEADERS, false);
        return new DefaultKafkaProducerFactory<>(props, new StringSerializer(),
                new JsonSerializer<>(kafkaObjectMapper()));
    }

    @Bean
    public KafkaTemplate<String, DomainEvent> kafkaTemplate() {
        return new KafkaTemplate<>(producerFactory());
    }

    @Bean
    public ConsumerFactory<String, DomainEvent> consumerFactory() {
        var deserializer = new JsonDeserializer<>(DomainEvent.class, kafkaObjectMapper());
        deserializer.addTrustedPackages("com.ticketing.*");
        deserializer.setUseTypeMapperForKey(false);

        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "order-service");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 10);
        return new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(), deserializer);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, DomainEvent> kafkaListenerContainerFactory() {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, DomainEvent>();
        factory.setConsumerFactory(consumerFactory());
        factory.setConcurrency(3);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        return factory;
    }

    /**
     * For {@link com.ticketing.order.kafka.OrderEventConsumer}: the saga's outcomes
     * (confirmed / failed / price-changed / cancelled), each of which moves an
     * order to its next status. Nothing else in order-service looks at an order
     * again, so an outcome that is lost leaves the order in its old status for good.
     *
     * <p>When the listener throws (e.g. the DB pool is briefly exhausted), this
     * error handler seeks back to that record and hands it to the listener again
     * after a pause: 1 s, 2 s, 4 s, 8 s, then every 15 s, about a minute in all
     * ({@code order.outcome-retry.*}). The records behind it wait, so an order's
     * events are still applied in the order they were sent. If the record still
     * fails after that, {@link #GIVE_UP} logs it with the order id and it is
     * skipped; its offset is committed so the skip is final, and the order needs
     * a manual fix.
     *
     * <p>During a pause the consumer thread sleeps, so every partition that thread
     * reads waits as well: with 3 threads and 10 partitions, 3–4 partitions of
     * that topic, for up to about a minute.
     *
     * <p>The cache listeners (TicketStateConsumer, EventHotnessConsumer) stay on
     * {@link #kafkaListenerContainerFactory}: a missed cache update does no lasting
     * harm and should not hold up the ones after it.
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, DomainEvent> orderOutcomeContainerFactory(
            @Value("${order.outcome-retry.initial-ms:1000}")      long initialMs,
            @Value("${order.outcome-retry.max-interval-ms:15000}") long maxIntervalMs,
            @Value("${order.outcome-retry.max-elapsed-ms:60000}")  long maxElapsedMs) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, DomainEvent>();
        factory.setConsumerFactory(consumerFactory());
        factory.setConcurrency(3);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);

        var backOff = new ExponentialBackOff(initialMs, 2.0);   // each pause twice the last...
        backOff.setMaxInterval(maxIntervalMs);                  // ...up to this
        backOff.setMaxElapsedTime(maxElapsedMs);                // stop once the pauses add up to this
        var errorHandler = new DefaultErrorHandler(GIVE_UP, backOff);
        errorHandler.setCommitRecovered(true);                  // commit the skipped record's offset
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }

    /** What happens to an outcome that still fails after the retries: logged, then skipped. */
    private static final ConsumerRecordRecoverer GIVE_UP = (record, ex) -> log.error(
            "Gave up on {} partition {} offset {} (orderId {}) after retrying for the whole retry window."
                    + " The order keeps its old status and needs a manual fix. Last error: {}",
            record.topic(), record.partition(), record.offset(), record.key(),
            NestedExceptionUtils.getMostSpecificCause(ex).toString());
}
