package com.ticketing.ticket.cache;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.common.cache.Jitter;
import com.ticketing.ticket.config.TicketCacheProperties;
import com.ticketing.ticket.dto.response.TicketResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * L2 cache: ticket data in Redis, shared by every ticket-service pod.
 *
 * <pre>
 *   ticket:cache:{ticketId}         one ticket
 *   ticket:cache:event:{eventId}    every ticket of one event
 * </pre>
 *
 * Each entry lives {@code ticket-cache.l2.ttl-seconds × (1 ± jitter)}, drawn at
 * write time: entries written together do not all expire together.
 *
 * <p>It is only a cache. A Redis error on read is a miss, on write or delete it
 * is logged and skipped: the request goes on to the database either way.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TicketL2Cache {

    static final String TICKET_PREFIX = "ticket:cache:";
    static final String EVENT_PREFIX  = "ticket:cache:event:";

    private static final TypeReference<List<TicketResponse>> TICKET_LIST = new TypeReference<>() {};

    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper                  objectMapper;
    private final TicketCacheProperties         properties;

    public Optional<TicketResponse> ticket(String ticketId) {
        return read(TICKET_PREFIX + ticketId, objectMapper.constructType(TicketResponse.class));
    }

    public Optional<List<TicketResponse>> eventTickets(String eventId) {
        return read(EVENT_PREFIX + eventId, objectMapper.constructType(TICKET_LIST));
    }

    public void putTicket(String ticketId, TicketResponse ticket) {
        write(TICKET_PREFIX + ticketId, ticket);
    }

    public void putEventTickets(String eventId, List<TicketResponse> tickets) {
        write(EVENT_PREFIX + eventId, tickets);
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

    // ── Redis access ─────────────────────────────────────────────────────────

    private <T> Optional<T> read(String key, JavaType type) {
        String json;
        try {
            json = redisTemplate.opsForValue().get(key);
        } catch (Exception e) {
            log.warn("L2 read failed key={}, treating as a miss: {}", key, e.getMessage());
            return Optional.empty();
        }
        if (json == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(json, type));
        } catch (Exception e) {
            log.warn("L2 entry unreadable key={}, treating as a miss: {}", key, e.getMessage());
            return Optional.empty();
        }
    }

    private void write(String key, Object value) {
        try {
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(value),
                    Jitter.around(properties.getL2().ttl(), properties.getJitter()));
        } catch (Exception e) {
            log.warn("L2 write failed key={}: {}", key, e.getMessage());
        }
    }

    private void delete(String key) {
        try {
            redisTemplate.delete(key);
        } catch (Exception e) {
            log.warn("L2 delete failed key={}: {}", key, e.getMessage());
        }
    }
}
