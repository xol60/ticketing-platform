package com.ticketing.ticket.service;

import com.ticketing.common.events.EventStatus;
import com.ticketing.common.events.TicketReleasedEvent;
import com.ticketing.common.events.TicketReserveCommand;
import com.ticketing.common.events.TicketReservedEvent;
import com.ticketing.ticket.cache.TicketL2Cache;
import com.ticketing.ticket.cache.TicketReadThrough;
import com.ticketing.ticket.client.PricingClient;
import com.ticketing.ticket.domain.model.Event;
import com.ticketing.ticket.domain.model.Ticket;
import com.ticketing.ticket.domain.model.TicketStatus;
import com.ticketing.ticket.domain.repository.EventRepository;
import com.ticketing.ticket.domain.repository.TicketRepository;
import com.ticketing.ticket.kafka.TicketEventPublisher;
import com.ticketing.ticket.mapper.TicketMapper;
import com.ticketing.ticket.watchdog.EventViewCounter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static java.time.temporal.ChronoUnit.DAYS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Reserving one ticket against a real Postgres and a real Redis.
 *
 * <ul>
 *   <li><b>A</b> — many sagas at the same moment: exactly one may get it. Only
 *       the outcome is checked, not which check stopped each loser: one that
 *       arrives while the winner's transaction runs is stopped by the Redis lock
 *       ({@code TICKET_LOCK_CONFLICT}), one that arrives after it finds the
 *       ticket RESERVED ({@code TICKET_UNAVAILABLE}). Timing decides which.</li>
 *   <li><b>B</b> — the database alone: a write based on an old version is
 *       rejected, and with the Redis lock out of the way one saga still wins.</li>
 *   <li><b>C</b> — the same saga delivered twice by Kafka: the repeat never
 *       redoes the work and never tells a winning saga it lost.</li>
 * </ul>
 */
@Testcontainers
@SpringBootTest(classes = TicketReserveRaceTest.Persistence.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE)
class TicketReserveRaceTest {

    static final int SAGAS = 16;

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /**
     * Only the persistence layer: Flyway builds the real schema, JPA maps the
     * real entities onto it. No Kafka, no web, none of the service's own beans.
     */
    @Configuration
    @ImportAutoConfiguration({
            DataSourceAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            TransactionAutoConfiguration.class})
    @EntityScan(basePackageClasses = Ticket.class)
    @EnableJpaRepositories(basePackageClasses = TicketRepository.class)
    static class Persistence {
    }

    static LettuceConnectionFactory redisFactory;
    static StringRedisTemplate      redis;

    @Autowired TicketRepository           ticketRepository;
    @Autowired EventRepository            eventRepository;
    @Autowired PlatformTransactionManager transactionManager;

    TicketEventPublisher publisher;
    TicketL2Cache        l2Cache;
    TicketService        service;
    ExecutorService      pool;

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
        // Real: repositories, transactions, Redis. Recorded: what gets published.
        // The rest is never reached by handleReserveCommand's decision.
        publisher = mock(TicketEventPublisher.class);
        l2Cache = mock(TicketL2Cache.class);
        service = serviceWith(redis);
        pool = Executors.newFixedThreadPool(SAGAS);
    }

    @AfterEach
    void stopThreads() {
        pool.shutdownNow();
    }

    // ── Test A: all layers on ────────────────────────────────────────────────

    @RepeatedTest(5)
    void exactlyOneSagaGetsTheTicket() throws Exception {
        Ticket before = seedAvailableTicket();

        reserveAllAtOnce(service, before.getId());

        // One winner, everyone else told why they lost.
        ArgumentCaptor<TicketReservedEvent> reserved = ArgumentCaptor.forClass(TicketReservedEvent.class);
        ArgumentCaptor<TicketReleasedEvent> released = ArgumentCaptor.forClass(TicketReleasedEvent.class);
        verify(publisher, times(1)).publishReserved(reserved.capture());
        verify(publisher, times(SAGAS - 1)).publishReleased(released.capture());
        assertThat(released.getAllValues())
                .extracting(TicketReleasedEvent::getReason)
                .allMatch(reason -> reason.equals("TICKET_LOCK_CONFLICT")
                                 || reason.equals("TICKET_UNAVAILABLE"));

        // The database agrees with the event, and was written exactly once.
        Ticket after = ticketRepository.findById(before.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(TicketStatus.RESERVED);
        assertThat(after.getLockedByOrderId()).isEqualTo(reserved.getValue().getOrderId());
        assertThat(after.getVersion()).isEqualTo(before.getVersion() + 1);

        // The winner gave the lock back.
        assertThat(redis.hasKey("ticket:lock:" + before.getId())).isFalse();
    }

    // ── Test B: the database on its own ──────────────────────────────────────

    /**
     * Two transactions read the ticket at the same version; one commits first.
     * The other's UPDATE carries the version it read, matches no row, and is
     * rejected. Driven step by step, so it happens on every run.
     */
    @Test
    void aWriteBasedOnAnOldVersionIsRejected() throws Exception {
        Ticket before = seedAvailableTicket();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CountDownLatch lateWriterHasRead = new CountDownLatch(1);
        CountDownLatch firstWriterCommitted = new CountDownLatch(1);

        Future<Throwable> lateWriter = pool.submit(() -> {
            try {
                tx.executeWithoutResult(status -> {
                    Ticket ticket = ticketRepository.findById(before.getId()).orElseThrow();
                    lateWriterHasRead.countDown();
                    await(firstWriterCommitted);       // the row changes under us here
                    ticket.reserve("order-late", "saga-late", "user-late", ticket.getFacePrice(), Instant.now().plusSeconds(120));
                    ticketRepository.saveAndFlush(ticket);
                });
                return null;
            } catch (Throwable e) {
                return e;
            }
        });

        lateWriterHasRead.await();
        tx.executeWithoutResult(status -> {
            Ticket ticket = ticketRepository.findById(before.getId()).orElseThrow();
            ticket.reserve("order-first", "saga-first", "user-first", ticket.getFacePrice(), Instant.now().plusSeconds(120));
            ticketRepository.saveAndFlush(ticket);
        });
        firstWriterCommitted.countDown();

        assertThat(lateWriter.get(10, SECONDS)).isInstanceOf(OptimisticLockingFailureException.class);
        Ticket after = ticketRepository.findById(before.getId()).orElseThrow();
        assertThat(after.getLockedByOrderId()).isEqualTo("order-first");
        assertThat(after.getVersion()).isEqualTo(before.getVersion() + 1);
    }

    /**
     * The Redis lock is gone (Redis lost the key, or it expired mid-flight):
     * every saga gets "the lock". The status check and {@code @Version} must
     * still let exactly one through, and tell the others the ticket is taken.
     */
    @RepeatedTest(5)
    void withoutTheRedisLockTheDatabaseStillAllowsOneWinner() throws Exception {
        Ticket before = seedAvailableTicket();
        TicketService noLock = serviceWith(lockAlwaysGranted());

        reserveAllAtOnce(noLock, before.getId());

        ArgumentCaptor<TicketReservedEvent> reserved = ArgumentCaptor.forClass(TicketReservedEvent.class);
        ArgumentCaptor<TicketReleasedEvent> released = ArgumentCaptor.forClass(TicketReleasedEvent.class);
        verify(publisher, times(1)).publishReserved(reserved.capture());
        verify(publisher, times(SAGAS - 1)).publishReleased(released.capture());
        assertThat(released.getAllValues())
                .extracting(TicketReleasedEvent::getReason)
                .containsOnly("TICKET_UNAVAILABLE");

        Ticket after = ticketRepository.findById(before.getId()).orElseThrow();
        assertThat(after.getLockedByOrderId()).isEqualTo(reserved.getValue().getOrderId());
        assertThat(after.getVersion()).isEqualTo(before.getVersion() + 1);
    }

    // ── Test C: the same saga delivered twice ────────────────────────────────
    //
    // Kafka delivers at least once. A consumer that does the work but dies, or
    // loses its partition, before acking gets the same command handed to another
    // consumer: same sagaId, same orderId, a second time.

    /** The first delivery finished: the repeat must repeat its answer, not redo the work. */
    @Test
    void aRedeliveryAfterTheFirstFinishedRepeatsTheSuccess() {
        Ticket before = seedAvailableTicket();
        TicketReserveCommand command = commandFor(before.getId(), "order-1");

        service.handleReserveCommand(command);
        service.handleReserveCommand(command);

        // "Reserved" twice (the saga ignores the repeat), never "released".
        ArgumentCaptor<TicketReservedEvent> reserved = ArgumentCaptor.forClass(TicketReservedEvent.class);
        verify(publisher, times(2)).publishReserved(reserved.capture());
        assertThat(reserved.getAllValues())
                .extracting(TicketReservedEvent::getSagaId)
                .containsOnly(command.getSagaId());
        verify(publisher, never()).publishReleased(any());

        // Written once: the repeat found its own reservation and stopped there.
        Ticket after = ticketRepository.findById(before.getId()).orElseThrow();
        assertThat(after.getLockedByOrderId()).isEqualTo("order-1");
        assertThat(after.getVersion()).isEqualTo(before.getVersion() + 1);
        verify(l2Cache, times(1)).evict(before.getId(), before.getEventId());
        assertThat(redis.hasKey(lockKey(before))).isFalse();
    }

    /** The first delivery is still working: the repeat must leave everything to it. */
    @Test
    void aRedeliveryWhileTheFirstIsStillWorkingStaysOutOfTheWay() {
        Ticket before = seedAvailableTicket();
        TicketReserveCommand command = commandFor(before.getId(), "order-1");
        // The first delivery holds the lock and has not written yet.
        redis.opsForValue().set(lockKey(before), command.getSagaId(), Duration.ofSeconds(30));

        service.handleReserveCommand(command);

        verifyNoInteractions(publisher);
        Ticket after = ticketRepository.findById(before.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(TicketStatus.AVAILABLE);
        assertThat(after.getVersion()).isEqualTo(before.getVersion());
        // The repeat did not take the first delivery's lock away.
        assertThat(redis.opsForValue().get(lockKey(before))).isEqualTo(command.getSagaId());
    }

    /**
     * The saga already owns the ticket. Its repeat arrives while another saga
     * holds the lock for a moment, on its way to TICKET_UNAVAILABLE. A "lock
     * conflict" answer here would fail the saga that actually won.
     */
    @Test
    void aRedeliveryDoesNotFailTheWinnerWhileAnotherSagaHoldsTheLock() {
        Ticket before = seedAvailableTicket();
        TicketReserveCommand command = commandFor(before.getId(), "order-1");
        service.handleReserveCommand(command);                                    // won
        redis.opsForValue().set(lockKey(before), "another-saga", Duration.ofSeconds(30));

        service.handleReserveCommand(command);                                    // redelivered

        // Told "reserved" again, as after any redelivery; never "released".
        verify(publisher, times(2)).publishReserved(any());
        verify(publisher, never()).publishReleased(any());
        Ticket after = ticketRepository.findById(before.getId()).orElseThrow();
        assertThat(after.getLockedByOrderId()).isEqualTo("order-1");
        assertThat(after.getVersion()).isEqualTo(before.getVersion() + 1);
    }

    /**
     * The repeat's SETNX fails because the first delivery still holds the lock;
     * by the time the repeat asks who holds it, the first delivery has finished
     * and deleted it. "Try to take" and "who has it" are two Redis calls, so
     * this gap exists. A mocked Redis puts the repeat inside it.
     */
    @Test
    void aRedeliveryDoesNotFailTheWinnerWhenTheLockVanishesBetweenTwoRedisCalls() {
        Ticket before = seedAvailableTicket();
        TicketReserveCommand command = commandFor(before.getId(), "order-1");
        service.handleReserveCommand(command);                                    // won

        serviceWith(lockTakenThenGone()).handleReserveCommand(command);           // redelivered

        verify(publisher, times(2)).publishReserved(any());
        verify(publisher, never()).publishReleased(any());
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * One saga per thread, all on the same ticket. Every thread waits at {@code go}
     * until all of them are parked there, then they are released together: as
     * close to "the same moment" as a test gets.
     */
    private void reserveAllAtOnce(TicketService target, String ticketId) throws Exception {
        CountDownLatch ready = new CountDownLatch(SAGAS);
        CountDownLatch go    = new CountDownLatch(1);
        List<Future<?>> sagas = new ArrayList<>();
        for (int i = 0; i < SAGAS; i++) {
            TicketReserveCommand command = new TicketReserveCommand(
                    "trace-" + i, UUID.randomUUID().toString(),
                    ticketId, "order-" + i, "user-" + i);
            sagas.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                target.handleReserveCommand(command);
                return null;
            }));
        }
        ready.await();
        go.countDown();
        for (Future<?> saga : sagas) {
            saga.get(30, SECONDS);          // rethrows anything a saga thread threw
        }
    }

    private TicketService serviceWith(RedisTemplate<String, String> redisTemplate) {
        return new TicketService(
                ticketRepository, mock(TicketMapper.class), publisher, redisTemplate,
                eventRepository, new TransactionTemplate(transactionManager),
                mock(PricingClient.class), mock(EventViewCounter.class),
                l2Cache, mock(TicketReadThrough.class));
    }

    /** What Kafka hands over on every delivery of one saga's reserve step. */
    private static TicketReserveCommand commandFor(String ticketId, String orderId) {
        return new TicketReserveCommand(
                "trace-" + orderId, UUID.randomUUID().toString(),
                ticketId, orderId, "user-" + orderId);
    }

    private static String lockKey(Ticket ticket) {
        return "ticket:lock:" + ticket.getId();
    }

    /** SETNX says "taken", then GET finds nobody: the holder finished in between. */
    @SuppressWarnings("unchecked")
    private static RedisTemplate<String, String> lockTakenThenGone() {
        RedisTemplate<String, String> template = mock(RedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        when(values.get(anyString())).thenReturn(null);
        return template;
    }

    /** A Redis whose SETNX always succeeds: the lock no longer excludes anyone. */
    @SuppressWarnings("unchecked")
    private static RedisTemplate<String, String> lockAlwaysGranted() {
        RedisTemplate<String, String> template = mock(RedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        return template;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** A fresh OPEN event with one AVAILABLE ticket, so repetitions never share a ticket. */
    private Ticket seedAvailableTicket() {
        Instant now = Instant.now();
        Event event = eventRepository.save(Event.builder()
                .id(UUID.randomUUID().toString())
                .name("Race test")
                .status(EventStatus.OPEN)
                .salesOpenAt(now.minus(1, DAYS))
                .salesCloseAt(now.plus(1, DAYS))
                .eventDate(now.plus(2, DAYS))
                .build());
        return ticketRepository.save(Ticket.builder()
                .id(UUID.randomUUID().toString())
                .eventId(event.getId())
                .eventName(event.getName())
                .section("A").row("1").seat("1")
                .status(TicketStatus.AVAILABLE)
                .facePrice(new BigDecimal("100.00"))
                .build());
    }
}
