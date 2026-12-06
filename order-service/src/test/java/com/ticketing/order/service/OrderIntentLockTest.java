package com.ticketing.order.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.order.client.EventValidationClient;
import com.ticketing.order.client.ReservationAccessClient;
import com.ticketing.order.domain.repository.OrderRepository;
import com.ticketing.order.dto.request.CreateOrderRequest;
import com.ticketing.order.kafka.OrderEventPublisher;
import com.ticketing.order.mapper.OrderMapper;
import com.ticketing.order.sse.OrderSseRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Layer 2 of the anti-oversell checks: the {@code order-intent:{ticketId}}
 * SETNX in {@link OrderService#createOrder}, against a real Redis.
 *
 * <p>Layer 1 (the per-pod ticket cache) is switched off here: it answers "not
 * taken" to everyone, as it does when the buyers sit on different pods or the
 * ticket.reserved event has not arrived yet. Everything behind layer 2 is
 * recorded, not run: an order that reaches {@code save} got past the lock.
 */
@Testcontainers
class OrderIntentLockTest {

    static final int BUYERS = 16;

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);

    static LettuceConnectionFactory redisFactory;
    static StringRedisTemplate      redis;

    OrderRepository         orders;
    OrderEventPublisher     publisher;
    EventValidationClient   eventStatus;
    ReservationAccessClient queue;
    ExecutorService         guards;
    ExecutorService         buyers;
    OrderService            service;

    @BeforeAll
    static void connectRedis() {
        redisFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        redisFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(redisFactory);
    }

    @AfterAll
    static void disconnectRedis() {
        redisFactory.destroy();
    }

    @BeforeEach
    void wire() {
        orders    = mock(OrderRepository.class);
        publisher = mock(OrderEventPublisher.class);

        // Both guards say yes unless a test says otherwise.
        eventStatus = mock(EventValidationClient.class);
        queue       = mock(ReservationAccessClient.class);
        when(eventStatus.isEventOpenForSales(anyString())).thenReturn(true);
        when(queue.isAllowedToPurchase(anyString(), anyString())).thenReturn(true);

        // Layer 1 off: a mocked cache never knows a ticket is taken.
        TicketStatusCache nobodyKnows = mock(TicketStatusCache.class);

        guards = Executors.newFixedThreadPool(2 * BUYERS);    // stands in for guardCheckExecutor
        buyers = Executors.newFixedThreadPool(BUYERS);
        OrderMapper mapper = mock(OrderMapper.class);
        service = new OrderService(
                orders, mapper, publisher, redis, new ObjectMapper(),
                eventStatus, queue, mock(OrderSseRegistry.class), guards, nobodyKnows,
                new OrderWriter(orders, mapper, publisher));
    }

    @AfterEach
    void stopThreads() {
        guards.shutdownNow();
        buyers.shutdownNow();
    }

    // ── One ticket, many buyers ──────────────────────────────────────────────

    @RepeatedTest(5)
    void exactlyOneCheckoutGetsPastTheIntentLock() throws Exception {
        String ticketId = newTicketId();

        List<Throwable> outcomes = checkoutAllAtOnce(ticketId);

        // One order; everyone else told to wait, before any order or event exists.
        assertThat(outcomes.stream().filter(Objects::isNull).count()).isEqualTo(1);
        assertThat(outcomes.stream().filter(Objects::nonNull).toList())
                .hasSize(BUYERS - 1)
                .allSatisfy(e -> assertThat(e)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("pending checkout"));
        verify(orders, times(1)).save(any());
        verify(publisher, times(1)).publishOrderCreated(
                any(), any(), any(), any(), eq(ticketId), any(), any());

        // The winner keeps the lock: ticket.reserved will remove it, or its 5 s TTL.
        assertThat(redis.hasKey(intentKey(ticketId))).isTrue();
        assertThat(redis.getExpire(intentKey(ticketId), SECONDS)).isBetween(1L, 5L);
    }

    @Test
    void checkoutsForOtherTicketsAreNotHeldUp() {
        checkout("user-1", newTicketId());
        checkout("user-2", newTicketId());

        verify(orders, times(2)).save(any());
    }

    // ── A checkout that fails gives the lock back ────────────────────────────
    //
    // Otherwise the next buyer of the ticket would be turned away for 5 s by a
    // checkout that no longer exists.

    @Test
    void aCheckoutForAClosedEventGivesTheLockBack() {
        String ticketId = newTicketId();
        when(eventStatus.isEventOpenForSales(ticketId)).thenReturn(false);

        assertThatThrownBy(() -> checkout("user-1", ticketId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not open for sales");

        assertThat(redis.hasKey(intentKey(ticketId))).isFalse();
    }

    @Test
    void aCheckoutTurnedAwayByTheQueueGivesTheLockBack() {
        String ticketId = newTicketId();
        when(queue.isAllowedToPurchase(ticketId, "user-not-their-turn")).thenReturn(false);

        assertThatThrownBy(() -> checkout("user-not-their-turn", ticketId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exclusive purchase window");

        assertThat(redis.hasKey(intentKey(ticketId))).isFalse();
        checkout("user-whose-turn-it-is", ticketId);               // not held up
        verify(orders, times(1)).save(any());
    }

    @Test
    void aCheckoutThatCannotSaveGivesTheLockBack() {
        String ticketId = newTicketId();
        when(orders.save(any())).thenThrow(new DataAccessResourceFailureException("database down"));

        assertThatThrownBy(() -> checkout("user-1", ticketId))
                .isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(redis.hasKey(intentKey(ticketId))).isFalse();
    }

    /**
     * A checkout stuck in its guards longer than the lock's 5 s TTL (a backed-up
     * guard pool, a slow network) loses the lock without knowing. Another buyer
     * takes it. When the slow one then fails, it must give back only its own
     * lock, not the one now held by the other buyer's pending checkout.
     */
    @Test
    void aCheckoutThatOutlivesItsLockDoesNotReleaseTheNextOne() throws Exception {
        String ticketId = newTicketId();
        CountDownLatch slowIsInItsGuard = new CountDownLatch(1);
        CountDownLatch letSlowFinish    = new CountDownLatch(1);
        when(queue.isAllowedToPurchase(ticketId, "user-slow")).thenAnswer(call -> {
            slowIsInItsGuard.countDown();
            letSlowFinish.await();
            return false;                                         // turned away in the end
        });

        Future<?> slow = buyers.submit(() -> checkout("user-slow", ticketId));
        slowIsInItsGuard.await();
        waitUntilGone(intentKey(ticketId), Duration.ofSeconds(8)); // its TTL runs out meanwhile

        checkout("user-b", ticketId);                             // takes the lock, order created
        letSlowFinish.countDown();
        assertThatThrownBy(() -> slow.get(10, SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IllegalStateException.class);

        // user-b's checkout is still pending, so the next buyer must still wait.
        assertThatThrownBy(() -> checkout("user-c", ticketId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pending checkout");
        verify(orders, times(1)).save(any());
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * One buyer per thread, all on the same ticket, released together. Returns
     * each buyer's outcome: {@code null} if the checkout went through, else
     * what it threw.
     */
    private List<Throwable> checkoutAllAtOnce(String ticketId) throws Exception {
        CountDownLatch ready = new CountDownLatch(BUYERS);
        CountDownLatch go    = new CountDownLatch(1);
        List<Future<Throwable>> pending = new ArrayList<>();
        for (int i = 0; i < BUYERS; i++) {
            String userId = "user-" + i;
            pending.add(buyers.submit(() -> {
                ready.countDown();
                go.await();
                try {
                    checkout(userId, ticketId);
                    return null;
                } catch (Throwable e) {
                    return e;
                }
            }));
        }
        ready.await();
        go.countDown();
        List<Throwable> outcomes = new ArrayList<>();
        for (Future<Throwable> outcome : pending) {
            outcomes.add(outcome.get(30, SECONDS));
        }
        return outcomes;
    }

    private void checkout(String userId, String ticketId) {
        CreateOrderRequest request = new CreateOrderRequest();
        request.setTicketId(ticketId);
        request.setRequestedPrice(new BigDecimal("100.00"));
        service.createOrder(userId, "trace-" + userId, request);
    }

    private static String newTicketId() {
        return "ticket-" + UUID.randomUUID();
    }

    private static String intentKey(String ticketId) {
        return "order-intent:" + ticketId;
    }

    private static void waitUntilGone(String key, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Boolean.TRUE.equals(redis.hasKey(key))) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError(key + " still present after " + timeout);
            }
            Thread.sleep(100);
        }
    }
}
