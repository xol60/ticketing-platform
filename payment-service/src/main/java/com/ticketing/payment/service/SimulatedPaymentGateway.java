package com.ticketing.payment.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Stands in for a real provider: charges succeed 80% of the time, refunds always.
 *
 * <p>Like a real one it remembers its answer per (order, attempt), and the
 * memory must outlive the pod that asked, or it would forget exactly when it
 * matters: so it sits in Redis, not in a field. Redis down therefore means
 * "provider unreachable" here. Orders need Redis anyway (order-service's
 * intent lock), so this stops no sale that could have gone through. A Redis
 * short of memory may drop an answer early; a real provider would not.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class SimulatedPaymentGateway implements ExternalPaymentGateway {

    static final String KEY_PREFIX = "simulated-gateway:charge:";

    /** Far longer than a payment can stay open here (a ticket's hold is 120 s). */
    private static final Duration MEMORY       = Duration.ofHours(24);
    private static final double   SUCCESS_RATE = 0.80;
    private static final String   DECLINED     = "DECLINED";

    private final RedisTemplate<String, String> redisTemplate;

    @Override
    public PaymentResult charge(String orderId, int attempt) {
        boolean approved = ThreadLocalRandom.current().nextDouble() < SUCCESS_RATE;
        String answer = approved
                ? "PAY-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase()
                : DECLINED;
        String kept = reach(() -> {
            // SET NX: of two calls with the same key, one decides and both see its answer.
            Boolean first = redisTemplate.opsForValue().setIfAbsent(key(orderId, attempt), answer, MEMORY);
            return Boolean.TRUE.equals(first) ? answer : redisTemplate.opsForValue().get(key(orderId, attempt));
        });
        if (kept == null) throw new PaymentGatewayException("Simulated gateway lost its answer");
        log.info("[SimulatedGateway] CHARGE orderId={} attempt={} -> {}", orderId, attempt, kept);
        return resultOf(kept, attempt);
    }

    @Override
    public Optional<PaymentResult> find(String orderId, int attempt) {
        String kept = reach(() -> redisTemplate.opsForValue().get(key(orderId, attempt)));
        log.info("[SimulatedGateway] FIND orderId={} attempt={} -> {}", orderId, attempt, kept);
        return Optional.ofNullable(kept).map(answer -> resultOf(answer, attempt));
    }

    @Override
    public void refund(String orderId, String reference) {
        log.info("[SimulatedGateway] REFUND orderId={} reference={}", orderId, reference);
    }

    private static PaymentResult resultOf(String kept, int attempt) {
        return DECLINED.equals(kept)
                ? PaymentResult.declined("Simulated gateway failure on attempt " + attempt)
                : PaymentResult.charged(kept);
    }

    private static String key(String orderId, int attempt) {
        return KEY_PREFIX + orderId + ":" + attempt;
    }

    private static String reach(Supplier<String> call) {
        try {
            return call.get();
        } catch (DataAccessException e) {
            throw new PaymentGatewayException("Simulated gateway unreachable: " + e.getMessage(), e);
        }
    }
}
