package com.ticketing.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.payment.domain.model.Payment;
import com.ticketing.payment.domain.model.PaymentStatus;
import com.ticketing.payment.dto.response.PaymentResponse;
import com.ticketing.payment.mapper.PaymentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Redis copy of charged and settled payments, for {@code GET /api/payments/{orderId}}.
 * Redis is shared by every pod, so a change made on one pod is seen on all.
 *
 * <ul>
 *   <li>PENDING and CANCELLATION_REQUESTED are not copied. They last seconds, so
 *       they are always read from the database; a reader that sees one leaves
 *       nothing behind. REFUND_REQUESTED is short too, but it follows SUCCESS,
 *       whose copy it must replace.</li>
 *   <li>A status change updates the copy after its commit. Before the commit,
 *       readers still load the old row and would copy it back.</li>
 *   <li>Each copy carries the row's {@code @Version}; a write keeps the newer
 *       one. A reader that loaded SUCCESS just before a refund and writes it
 *       late cannot put it back over REFUNDED.</li>
 * </ul>
 * A Redis error costs a database read. If Redis fails when a refund is
 * recorded, the SUCCESS copy stays until it expires ({@link #TTL}).
 */
@Component
@RequiredArgsConstructor
@Slf4j
class PaymentReadCache {

    static final String   KEY_PREFIX = "payment:view:";
    static final Duration TTL        = Duration.ofMinutes(5);

    private static final Set<PaymentStatus> COPIED =
            EnumSet.of(PaymentStatus.SUCCESS, PaymentStatus.FAILED,
                       PaymentStatus.REFUND_REQUESTED, PaymentStatus.REFUNDED);

    /**
     * KEYS[1]: the payment's hash. ARGV: version, JSON, lifetime in ms.
     * Redis runs a script alone, so nothing can write between the check and the write.
     */
    private static final RedisScript<Long> WRITE_IF_NEWER = new DefaultRedisScript<>("""
            local held = tonumber(redis.call('HGET', KEYS[1], 'version'))
            if held and held >= tonumber(ARGV[1]) then return 0 end
            redis.call('HSET', KEYS[1], 'version', ARGV[1], 'json', ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper                  objectMapper;
    private final PaymentMapper                 mapper;

    /** The copy for this order; empty when there is none or it cannot be read. */
    Optional<PaymentResponse> get(String orderId) {
        try {
            Object json = redisTemplate.opsForHash().get(KEY_PREFIX + orderId, "json");
            if (json == null) return Optional.empty();
            return Optional.of(objectMapper.readValue((String) json, PaymentResponse.class));
        } catch (Exception e) {
            log.warn("[PaymentReadCache] Read failed for orderId={}: {}", orderId, e.toString());
            return Optional.empty();
        }
    }

    /** Copies this row if its status is one we copy and Redis holds no newer copy. */
    void put(Payment payment) {
        if (!COPIED.contains(payment.getStatus()) || payment.getVersion() == null) return;
        try {
            redisTemplate.execute(WRITE_IF_NEWER,
                    List.of(KEY_PREFIX + payment.getOrderId()),
                    payment.getVersion().toString(),
                    objectMapper.writeValueAsString(mapper.toResponse(payment)),
                    Long.toString(TTL.toMillis()));
        } catch (Exception e) {
            log.warn("[PaymentReadCache] Write failed for orderId={}: {}", payment.getOrderId(), e.toString());
        }
    }

    /**
     * Call inside every transaction that changes a payment's status. Once it
     * commits, the row (with the version the commit gave it) is copied by
     * {@link #put}; if it rolls back, nothing happens.
     */
    void putAfterCommit(Payment payment) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                put(payment);
            }
        });
    }
}
