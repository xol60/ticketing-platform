package com.ticketing.payment.service;

import com.ticketing.payment.config.RedisConfig;
import com.ticketing.payment.service.ExternalPaymentGateway.PaymentGatewayException;
import com.ticketing.payment.service.ExternalPaymentGateway.PaymentResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The simulated provider must keep the promises {@link ExternalPaymentGateway} makes, across pods. */
@Testcontainers
class SimulatedPaymentGatewayTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);

    static SimulatedPaymentGateway podA;
    static SimulatedPaymentGateway podB;

    @BeforeAll
    static void connect() {
        podA = new SimulatedPaymentGateway(redis(REDIS.getHost(), REDIS.getMappedPort(6379)));
        podB = new SimulatedPaymentGateway(redis(REDIS.getHost(), REDIS.getMappedPort(6379)));
    }

    /** 40 orders: with 20% declines, both kinds of answer are practically certain to appear. */
    @Test
    void theSameAttemptGetsTheSameAnswerFromEveryPod() {
        Set<Boolean> kinds = new HashSet<>();
        for (int i = 0; i < 40; i++) {
            PaymentResult first = podA.charge("order-" + i, 1);
            assertThat(podB.charge("order-" + i, 1)).isEqualTo(first);
            assertThat(podB.find("order-" + i, 1)).contains(first);
            kinds.add(first.success());
        }
        assertThat(kinds).containsExactlyInAnyOrder(true, false);
    }

    @Test
    void aChargeNeverAskedForIsNotFound() {
        podA.charge("asked", 1);

        assertThat(podA.find("asked", 2)).isEmpty();
        assertThat(podA.find("never-asked", 1)).isEmpty();
    }

    @Test
    void withoutItsMemoryItGivesNoAnswer() {
        SimulatedPaymentGateway cutOff = new SimulatedPaymentGateway(redis("127.0.0.1", 1));

        assertThatThrownBy(() -> cutOff.charge("order", 1)).isInstanceOf(PaymentGatewayException.class);
        assertThatThrownBy(() -> cutOff.find("order", 1)).isInstanceOf(PaymentGatewayException.class);
    }

    private static RedisTemplate<String, String> redis(String host, int port) {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(host, port);
        factory.afterPropertiesSet();
        factory.start();
        return new RedisConfig().redisTemplate(factory);
    }
}
