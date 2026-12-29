package com.ticketing.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.common.events.PaymentCancelCommand;
import com.ticketing.common.events.PaymentChargeCommand;
import com.ticketing.payment.config.KafkaConfig;
import com.ticketing.payment.config.RedisConfig;
import com.ticketing.payment.domain.model.Payment;
import com.ticketing.payment.domain.model.PaymentStatus;
import com.ticketing.payment.domain.repository.PaymentRepository;
import com.ticketing.payment.dto.response.PaymentResponse;
import com.ticketing.payment.kafka.PaymentEventPublisher;
import com.ticketing.payment.mapper.PaymentMapperImpl;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code GET /api/payments/{orderId}} while workers and cancels change the
 * payment: real Spring wiring, the app's ObjectMapper, a real Postgres and a
 * real Redis (the copy is written by a Lua script, which only Redis runs).
 */
@Testcontainers
@SpringBootTest(classes = PaymentReadCacheTest.App.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE)
class PaymentReadCacheTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host",     REDIS::getHost);
        registry.add("spring.data.redis.port",     () -> REDIS.getMappedPort(6379));
    }

    @Configuration
    @ImportAutoConfiguration({
            DataSourceAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            TransactionAutoConfiguration.class})
    @EntityScan(basePackageClasses = Payment.class)
    @EnableJpaRepositories(basePackageClasses = PaymentRepository.class)
    @Import({PaymentService.class, PaymentReadCache.class, PaymentMapperImpl.class, RedisConfig.class})
    static class App {

        /** The payment-service's only ObjectMapper bean, as the app builds it. */
        @Bean
        ObjectMapper objectMapper() {
            return new KafkaConfig().kafkaObjectMapper();
        }

        @Bean
        ExternalPaymentGateway gateway() {
            ExternalPaymentGateway gateway = mock(ExternalPaymentGateway.class);
            when(gateway.charge(anyString(), anyInt())).thenAnswer(call ->
                    new ExternalPaymentGateway.PaymentResult(true, "PAY-" + call.getArgument(0), null));
            return gateway;
        }

        @Bean
        PaymentEventPublisher publisher() {
            return mock(PaymentEventPublisher.class);
        }
    }

    @Autowired PaymentService                service;
    @Autowired PaymentReadCache              readCache;
    @Autowired PaymentRepository             paymentRepository;
    @Autowired RedisTemplate<String, String> redisTemplate;

    @BeforeEach
    void clean() {
        paymentRepository.deleteAll();
        redisTemplate.delete(redisTemplate.keys(PaymentReadCache.KEY_PREFIX + "*"));
    }

    /** The UI reads while the payment is PENDING, a worker charges it, the UI reads again. */
    @Test
    void aReadAfterTheWorkerChargesSeesSuccess() {
        PaymentChargeCommand cmd = charge();
        service.processPayment(cmd);
        assertThat(service.getPaymentByOrderId(cmd.getOrderId()).getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(redisTemplate.hasKey(key(cmd))).as("PENDING is not copied").isFalse();

        assertThat(service.processNextDue()).isTrue();

        assertThat(service.getPaymentByOrderId(cmd.getOrderId()).getStatus()).isEqualTo(PaymentStatus.SUCCESS);
    }

    /** SUCCESS is copied on the first read; the refund then replaces the copy. */
    @Test
    void aReadAfterARefundSeesRefunded() {
        PaymentChargeCommand cmd = charge();
        service.processPayment(cmd);
        service.processNextDue();
        assertThat(service.getPaymentByOrderId(cmd.getOrderId()).getStatus()).isEqualTo(PaymentStatus.SUCCESS);

        service.cancelPayment(cancel(cmd));
        assertThat(service.getPaymentByOrderId(cmd.getOrderId()).getStatus())
                .as("SUCCESS is gone as soon as the refund is owed").isEqualTo(PaymentStatus.REFUND_REQUESTED);
        assertThat(service.processNextDue()).as("a worker gives the refund").isTrue();

        Payment row = paymentRepository.findByOrderId(cmd.getOrderId()).orElseThrow();
        assertThat(row.getStatus()).as("database").isEqualTo(PaymentStatus.REFUNDED);
        assertThat(service.getPaymentByOrderId(cmd.getOrderId()).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(redisTemplate.opsForHash().get(key(cmd), "version"))
                .as("the copy carries the version the refund committed").isEqualTo(row.getVersion().toString());
    }

    /** The worker's commit wrote the copy; with the row gone, only Redis can answer. */
    @Test
    void theCopyIsServedWithoutTheDatabase() {
        PaymentChargeCommand cmd = charge();
        service.processPayment(cmd);
        service.processNextDue();

        paymentRepository.deleteAll();

        PaymentResponse response = service.getPaymentByOrderId(cmd.getOrderId());
        assertThat(response.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(response.getPaymentReference()).isEqualTo("PAY-" + cmd.getOrderId());
        assertThat(response.getAmount()).isEqualByComparingTo("100.00");
    }

    /**
     * A reader loads the row (SUCCESS) just before a refund commits, and its
     * write reaches Redis only after the refund's: it must not put SUCCESS back.
     */
    @Test
    void aLateCopyOfAnOlderRowDoesNotReplaceANewerOne() {
        PaymentChargeCommand cmd = charge();
        service.processPayment(cmd);
        service.processNextDue();
        Payment asTheReaderLoadedIt = paymentRepository.findByOrderId(cmd.getOrderId()).orElseThrow();

        service.cancelPayment(cancel(cmd));
        service.processNextDue();
        readCache.put(asTheReaderLoadedIt);

        assertThat(service.getPaymentByOrderId(cmd.getOrderId()).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    private static String key(PaymentChargeCommand cmd) {
        return PaymentReadCache.KEY_PREFIX + cmd.getOrderId();
    }

    private static PaymentCancelCommand cancel(PaymentChargeCommand cmd) {
        return new PaymentCancelCommand(cmd.getTraceId(), cmd.getSagaId(), cmd.getOrderId(), null);
    }

    private static PaymentChargeCommand charge() {
        String orderId = UUID.randomUUID().toString();
        return new PaymentChargeCommand("trace-" + orderId, UUID.randomUUID().toString(),
                orderId, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                new BigDecimal("100.00"), Instant.now().plusSeconds(120));
    }
}
