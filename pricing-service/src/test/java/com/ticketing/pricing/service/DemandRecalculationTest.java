package com.ticketing.pricing.service;

import com.ticketing.common.events.PriceUpdatedEvent;
import com.ticketing.pricing.client.TicketValidationClient;
import com.ticketing.pricing.domain.model.EventPriceRule;
import com.ticketing.pricing.domain.repository.EventPriceRuleRepository;
import com.ticketing.pricing.domain.repository.PriceHistoryRepository;
import com.ticketing.pricing.kafka.PricingEventPublisher;
import com.ticketing.pricing.mapper.PriceRuleMapper;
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
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Sold-ticket counts from ticket-service turned into demand and surge, against a
 * real Postgres built by the service's own migrations.
 *
 * <p>{@link PricingService} is a real Spring bean here, so its
 * {@code @Transactional} is applied exactly as in production. The counter this
 * replaced failed for want of a transaction, and a hand-built service would have
 * hidden that.
 */
@Testcontainers
@SpringBootTest(classes = DemandRecalculationTest.Persistence.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE)
class DemandRecalculationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /** The persistence layer plus the real PricingService; its other collaborators are mocks. */
    @Configuration
    @ImportAutoConfiguration({
            DataSourceAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            TransactionAutoConfiguration.class})
    @EntityScan(basePackageClasses = EventPriceRule.class)
    @EnableJpaRepositories(basePackageClasses = EventPriceRuleRepository.class)
    @Import(PricingService.class)
    static class Persistence {
    }

    @MockBean PriceRuleMapper        mapper;
    @MockBean PricingEventPublisher  publisher;
    @MockBean TicketValidationClient ticketService;

    @Autowired PricingService         pricing;
    @Autowired EventPriceRuleRepository rules;
    @Autowired PriceHistoryRepository history;

    @BeforeEach
    void emptyTables() {
        history.deleteAll();
        rules.deleteAll();
    }

    /** maxSurge 1.5, no event date: surge = 1 + 0.5 × sold/total. */
    @Test
    void soldTicketsDriveTheSurge() {
        String eventId = seedRule(100, 0);

        pricing.recalculatePrices(Map.of(eventId, 40L));

        EventPriceRule rule = rules.findByEventId(eventId).orElseThrow();
        assertThat(rule.getSoldTickets()).isEqualTo(40);
        assertThat(rule.getDemandFactor()).isEqualTo(0.4);
        assertThat(rule.getSurgeMultiplier()).isEqualByComparingTo("1.2");

        ArgumentCaptor<PriceUpdatedEvent> announced = ArgumentCaptor.forClass(PriceUpdatedEvent.class);
        verify(publisher).publishPriceUpdated(announced.capture());
        assertThat(announced.getValue().getEventId()).isEqualTo(eventId);
        assertThat(announced.getValue().getNewPrice()).isEqualByComparingTo("1.2");
    }

    /**
     * ticket-service leaves out events with nothing sold. The stored count must
     * follow, even though the surge (1.0 before and after) does not move.
     */
    @Test
    void anEventMissingFromTheCountsHasSoldNothing() {
        String eventId = seedRule(100, 30);

        pricing.recalculatePrices(Map.of());

        EventPriceRule rule = rules.findByEventId(eventId).orElseThrow();
        assertThat(rule.getSoldTickets()).isZero();
        assertThat(rule.getDemandFactor()).isZero();
        verify(publisher, never()).publishPriceUpdated(org.mockito.ArgumentMatchers.any());
    }

    /** More sold than the rule thinks the venue holds: capped, not rejected by the CHECK. */
    @Test
    void aCountAboveTheVenueSizeIsCappedAtIt() {
        String eventId = seedRule(100, 0);

        pricing.recalculatePrices(Map.of(eventId, 130L));

        EventPriceRule rule = rules.findByEventId(eventId).orElseThrow();
        assertThat(rule.getSoldTickets()).isEqualTo(100);
        assertThat(rule.getSurgeMultiplier()).isEqualByComparingTo("1.5");
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private String seedRule(int totalTickets, int soldTickets) {
        String eventId = UUID.randomUUID().toString();
        rules.save(EventPriceRule.builder()
                .eventId(eventId)
                .eventName("Demand test")
                .totalTickets(totalTickets)
                .soldTickets(soldTickets)
                .maxSurge(new BigDecimal("1.5"))
                .build());
        return eventId;
    }
}
