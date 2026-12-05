package com.ticketing.ticket.domain.repository;

import com.ticketing.common.events.EventStatus;
import com.ticketing.ticket.domain.model.Event;
import com.ticketing.ticket.domain.model.Ticket;
import com.ticketing.ticket.domain.model.TicketStatus;
import org.junit.jupiter.api.Test;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static java.time.temporal.ChronoUnit.DAYS;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What ticket-service reports to pricing-service as "sold", against the real
 * schema: RESERVED and CONFIRMED count, nothing else does.
 */
@Testcontainers
@SpringBootTest(classes = SoldTicketCountTest.Persistence.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE)
class SoldTicketCountTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /** Only the persistence layer: Flyway builds the real schema, JPA maps the real entities. */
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

    @Autowired TicketRepository tickets;
    @Autowired EventRepository  events;

    @Test
    void reservedAndConfirmedTicketsCountAsSoldPerEvent() {
        String concert = seedEvent(
                TicketStatus.RESERVED, TicketStatus.CONFIRMED, TicketStatus.CONFIRMED,
                TicketStatus.AVAILABLE, TicketStatus.RELEASED, TicketStatus.CANCELLED);
        String play = seedEvent(TicketStatus.RESERVED);
        String unsold = seedEvent(TicketStatus.AVAILABLE, TicketStatus.AVAILABLE);

        Map<String, Long> sold = tickets.countSoldTicketsByEvent();

        assertThat(sold).containsEntry(concert, 3L);
        assertThat(sold).containsEntry(play, 1L);
        assertThat(sold).doesNotContainKey(unsold);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** A fresh event with one ticket per given status, each on its own seat. */
    private String seedEvent(TicketStatus... statuses) {
        Instant now = Instant.now();
        Event event = events.save(Event.builder()
                .id(UUID.randomUUID().toString())
                .name("Sold count test")
                .status(EventStatus.OPEN)
                .salesOpenAt(now.minus(1, DAYS))
                .salesCloseAt(now.plus(1, DAYS))
                .eventDate(now.plus(2, DAYS))
                .build());
        for (int seat = 0; seat < statuses.length; seat++) {
            tickets.save(Ticket.builder()
                    .id(UUID.randomUUID().toString())
                    .eventId(event.getId())
                    .eventName(event.getName())
                    .section("A").row("1").seat(String.valueOf(seat + 1))
                    .status(statuses[seat])
                    .facePrice(new BigDecimal("100.00"))
                    .build());
        }
        return event.getId();
    }
}
