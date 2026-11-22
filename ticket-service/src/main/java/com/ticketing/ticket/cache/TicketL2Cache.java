package com.ticketing.ticket.cache;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ticketing.common.cache.Jitter;
import com.ticketing.ticket.config.TicketCacheProperties;
import com.ticketing.ticket.dto.response.TicketResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

/**
 * L2 cache: ticket data in Redis, shared by every ticket-service pod.
 *
 * <pre>
 *   ticket:cache:v2:{ticketId}         one ticket
 *   ticket:cache:v2:event:{eventId}    every ticket of one event
 *   ticket:cache-lock:{key}            "a pod is reloading {key}", for refresh-lock-millis
 * </pre>
 *
 * <h3>Fresh, stale, gone</h3>
 * Each entry stores, next to the data, the lifetime it was written with
 * ({@code ttl}) and how long it counts as fresh ({@code fresh}), both drawn
 * with jitter at write time. Its age is {@code ttl − PTTL}: both numbers come
 * from Redis, so no pod's clock is involved.
 * <ul>
 *   <li><b>Fresh</b> (age &lt; fresh): served.
 *   <li><b>Stale</b> (age ≥ fresh, key still there): the reader tries to take
 *       the reload lock, once, without waiting. Whoever gets it reloads from
 *       the database, writes the new entry and returns it; everyone else, on
 *       any pod, returns the stale value at once. So a stale key is reloaded
 *       once for all pods, and nobody waits for anybody's reload.
 *   <li><b>Gone</b> (missing, unreadable, or Redis unreachable): the reader
 *       loads from the database. Pods are not coordinated here: at most one
 *       load per pod, since within a pod L1 makes concurrent misses share one.
 *       A hot key rarely gets here: it is read, and so reloaded, while stale.
 * </ul>
 * A reload that fails serves the stale value. A reload that finds nothing
 * (the ticket was deleted) deletes the entry.
 *
 * <h3>Why "v2" keys</h3>
 * The previous version stored plain JSON under {@code ticket:cache:*}. An old
 * pod reading this format as a TicketResponse would get an empty ticket
 * (unknown fields are ignored), so during a rolling deploy the two formats
 * must not share keys.
 *
 * <p>It is only a cache: a Redis error never fails a request, it falls through
 * to the database.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TicketL2Cache {

    static final String TICKET_PREFIX = "ticket:cache:v2:";
    static final String EVENT_PREFIX  = "ticket:cache:v2:event:";
    static final String LOCK_PREFIX   = "ticket:cache-lock:";

    private static final TypeReference<List<TicketResponse>> TICKET_LIST = new TypeReference<>() {};

    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper                  objectMapper;
    private final TicketCacheProperties         properties;

    /** @param source the database read; returns null when the ticket does not exist */
    public TicketResponse ticket(String ticketId, Supplier<TicketResponse> source) {
        return getOrLoad(TICKET_PREFIX + ticketId, objectMapper.constructType(TicketResponse.class), source);
    }

    /** @param source the database read; an empty list is a valid answer and is cached */
    public List<TicketResponse> eventTickets(String eventId, Supplier<List<TicketResponse>> source) {
        return getOrLoad(EVENT_PREFIX + eventId, objectMapper.constructType(TICKET_LIST), source);
    }

    /** After a ticket changes: its own entry and its event's list. */
    public void evict(String ticketId, String eventId) {
        delete(TICKET_PREFIX + ticketId);
        if (eventId != null) {
            delete(EVENT_PREFIX + eventId);
        }
    }

    /** After tickets are added to an event: only the event's list is affected. */
    public void evictEvent(String eventId) {
        delete(EVENT_PREFIX + eventId);
    }

    // ── Fresh / stale / gone ─────────────────────────────────────────────────

    <T> T getOrLoad(String key, JavaType type, Supplier<T> source) {
        Entry<T> entry = read(key, type);
        if (entry == null) {
            return loadAndStore(key, source);                  // gone
        }
        if (entry.fresh()) {
            return entry.value();                               // fresh
        }
        if (!takeReloadLock(key)) {
            return entry.value();                               // stale, another reader is on it
        }
        try {
            return loadAndStore(key, source);                   // stale, our turn
        } catch (RuntimeException e) {
            log.warn("L2 reload failed key={}, serving the stale entry: {}", key, e.toString());
            return entry.value();
        }
    }

    private <T> T loadAndStore(String key, Supplier<T> source) {
        T value = source.get();
        if (value == null) {
            delete(key);
        } else {
            write(key, value);
        }
        return value;
    }

    private record Entry<T>(T value, boolean fresh) {}

    /** The entry and whether it is fresh; null when gone or unreadable. One round trip. */
    private <T> Entry<T> read(String key, JavaType type) {
        List<Object> replies;
        try {
            replies = redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                byte[] raw = rawKey(key);
                connection.stringCommands().get(raw);
                connection.keyCommands().pTtl(raw);
                return null;
            });
        } catch (Exception e) {
            log.warn("L2 read failed key={}, treating as a miss: {}", key, e.getMessage());
            return null;
        }
        String json = (String) replies.get(0);
        Long   pttl = (Long) replies.get(1);
        if (json == null || pttl == null || pttl == -2) {
            return null;                                         // -2: the key is gone
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!root.hasNonNull("ttl") || !root.hasNonNull("fresh") || !root.has("data")) {
                throw new IllegalStateException("not a v2 entry");
            }
            T value = objectMapper.readerFor(type).readValue(root.get("data"));
            long age = root.get("ttl").asLong() - pttl;
            // pttl -1 (no expiry) should not happen; if it does, the age is unknown: stale.
            boolean fresh = pttl >= 0 && age < root.get("fresh").asLong();
            return new Entry<>(value, fresh);
        } catch (Exception e) {
            log.warn("L2 entry unreadable key={}, treating as a miss: {}", key, e.getMessage());
            return null;
        }
    }

    private void write(String key, Object value) {
        TicketCacheProperties.L2 l2 = properties.getL2();
        long ttl   = Jitter.around(l2.ttl(), properties.getJitter()).toMillis();
        long fresh = Jitter.around(l2.fresh(), properties.getJitter()).toMillis();
        try {
            ObjectNode envelope = objectMapper.createObjectNode();
            envelope.put("fresh", fresh);
            envelope.put("ttl", ttl);
            envelope.set("data", objectMapper.valueToTree(value));
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(envelope), Duration.ofMillis(ttl));
        } catch (Exception e) {
            log.warn("L2 write failed key={}: {}", key, e.getMessage());
        }
    }

    /** SET NX PX, one attempt. A Redis error counts as "not ours": serving stale beats a reload storm. */
    private boolean takeReloadLock(String key) {
        try {
            return Boolean.TRUE.equals(redisTemplate.opsForValue()
                    .setIfAbsent(LOCK_PREFIX + key, "1", properties.getL2().refreshLock()));
        } catch (Exception e) {
            log.warn("L2 reload lock failed key={}, serving the stale entry: {}", key, e.getMessage());
            return false;
        }
    }

    private void delete(String key) {
        try {
            redisTemplate.delete(key);
        } catch (Exception e) {
            log.warn("L2 delete failed key={}: {}", key, e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private byte[] rawKey(String key) {
        return ((RedisSerializer<String>) redisTemplate.getKeySerializer()).serialize(key);
    }
}
