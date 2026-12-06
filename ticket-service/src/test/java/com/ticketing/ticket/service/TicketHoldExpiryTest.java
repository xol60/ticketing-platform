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
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static java.time.temporal.ChronoUnit.DAYS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What happens to a reserved ticket when its hold runs out while the payment is
 * still slow, against a real Postgres. The watchdog is driven by hand: calling
 * {@code releaseStuckReservations(t)} is the watchdog's tick at time {@code t}.
 *
 * <ul>
 *   <li>The reserved event tells the saga when the hold ends; the saga passes it
 *       on to payment-service as the charge deadline.</li>
 *   <li>The watchdog keeps the ticket for {@link TicketService#CHARGE_GRACE}
 *       past that end, so a charge started just before it can still finish.</li>
 *   <li>When it does release, the event is addressed to the saga holding the
 *       ticket, not to the order: the two have different ids.</li>
 * </ul>
 */
@Testcontainers
@SpringBootTest(classes = TicketHoldExpiryTest.Persistence.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE)
class TicketHoldExpiryTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /** Only the persistence layer: Flyway builds the real schema (V8 included). */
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

    @Autowired TicketRepository           ticketRepository;
    @Autowired EventRepository            eventRepository;
    @Autowired PlatformTransactionManager transactionManager;

    TicketEventPublisher publisher;
    TicketService        service;

    @BeforeEach
    void wire() {
        // Every test starts with no tickets, so a watchdog tick sees only its own.
        ticketRepository.deleteAll();
        publisher = mock(TicketEventPublisher.class);
        service = new TicketService(
                ticketRepository, mock(TicketMapper.class), publisher, lockAlwaysGranted(),
                eventRepository, new TransactionTemplate(transactionManager),
                mock(PricingClient.class), mock(EventViewCounter.class),
                mock(TicketL2Cache.class), mock(TicketReadThrough.class));
    }

    @Test
    void theReservedEventSaysWhenTheHoldEnds() {
        Ticket ticket = seedAvailableTicket();
        TicketReserveCommand cmd = commandFor(ticket.getId());
        Instant before = Instant.now();

        service.handleReserveCommand(cmd);

        ArgumentCaptor<TicketReservedEvent> reserved = ArgumentCaptor.forClass(TicketReservedEvent.class);
        verify(publisher).publishReserved(reserved.capture());
        Ticket held = ticketRepository.findById(ticket.getId()).orElseThrow();

        // The event carries the same instant the database holds, about 120 s out.
        assertThat(reserved.getValue().getReservedUntil())
                .isCloseTo(held.getReservedUntil(), within(1, java.time.temporal.ChronoUnit.MILLIS))
                .isBetween(before.plusSeconds(119), before.plusSeconds(122));
        // And the ticket remembers which saga holds it.
        assertThat(held.getLockedBySagaId()).isEqualTo(cmd.getSagaId());
    }

    @Test
    void theTicketIsKeptThroughTheChargeGrace() {
        Ticket ticket = seedAvailableTicket();
        service.handleReserveCommand(commandFor(ticket.getId()));
        Instant holdEnds = ticketRepository.findById(ticket.getId()).orElseThrow().getReservedUntil();

        // A watchdog tick after the hold ended, but within the grace: a charge
        // that started just before the deadline may still be at the gateway.
        int released = service.releaseStuckReservations(holdEnds.plus(TicketService.CHARGE_GRACE).minusSeconds(1));

        assertThat(released).isZero();
        assertThat(ticketRepository.findById(ticket.getId()).orElseThrow().getStatus())
                .isEqualTo(TicketStatus.RESERVED);
        verify(publisher, never()).publishReleased(any());
    }

    @Test
    void theWatchdogsReleaseIsAddressedToTheHoldingSaga() {
        Ticket ticket = seedAvailableTicket();
        TicketReserveCommand cmd = commandFor(ticket.getId());
        service.handleReserveCommand(cmd);
        Instant holdEnds = ticketRepository.findById(ticket.getId()).orElseThrow().getReservedUntil();

        int released = service.releaseStuckReservations(holdEnds.plus(TicketService.CHARGE_GRACE).plusSeconds(1));

        assertThat(released).isEqualTo(1);
        ArgumentCaptor<TicketReleasedEvent> event = ArgumentCaptor.forClass(TicketReleasedEvent.class);
        verify(publisher).publishReleased(event.capture());
        // The saga finds its state by sagaId. With the orderId here it found none
        // and ignored the release.
        assertThat(event.getValue().getSagaId()).isEqualTo(cmd.getSagaId());
        assertThat(event.getValue().getOrderId()).isEqualTo(cmd.getOrderId());
        assertThat(event.getValue().getReason()).isEqualTo("WATCHDOG_STUCK_RESERVATION");

        Ticket after = ticketRepository.findById(ticket.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(TicketStatus.AVAILABLE);
        assertThat(after.getLockedBySagaId()).isNull();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** orderId and sagaId are two different UUIDs, as order-service makes them. */
    private static TicketReserveCommand commandFor(String ticketId) {
        String orderId = UUID.randomUUID().toString();
        return new TicketReserveCommand(
                "trace-" + orderId, UUID.randomUUID().toString(),
                ticketId, orderId, UUID.randomUUID().toString());   // user ids fit VARCHAR(36)
    }

    /** One saga at a time here, so the Redis lock never says no. */
    @SuppressWarnings("unchecked")
    private static RedisTemplate<String, String> lockAlwaysGranted() {
        RedisTemplate<String, String> template = mock(RedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        return template;
    }

    private Ticket seedAvailableTicket() {
        Instant now = Instant.now();
        Event event = eventRepository.save(Event.builder()
                .id(UUID.randomUUID().toString())
                .name("Hold expiry test")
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
