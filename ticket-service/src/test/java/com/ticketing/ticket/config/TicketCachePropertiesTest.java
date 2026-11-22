package com.ticketing.ticket.config;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TicketCachePropertiesTest {

    static ValidatorFactory factory;
    static Validator validator;

    @BeforeAll
    static void init() {
        factory   = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void close() {
        factory.close();
    }

    @Test
    void defaultsAreValid() {
        assertThat(validator.validate(new TicketCacheProperties())).isEmpty();
    }

    @Test
    void refreshMustComeBeforeTheShortestLifetime() {
        TicketCacheProperties p = new TicketCacheProperties();
        p.getL1().setRefreshSeconds(27);   // 30 s − 10 % = 27 s: some entries would expire first

        assertThat(validator.validate(p)).extracting(ConstraintViolation::getMessage)
                .containsExactly("ticket-cache.l1.refresh-seconds must be below the shortest L1 lifetime, "
                        + "ttl-seconds × (1 − jitter)");
    }

    @Test
    void l2NeedsAStaleWindow() {
        TicketCacheProperties p = new TicketCacheProperties();
        p.getL2().setFreshSeconds(75);     // 75 × 1.1 = 82.5 ≥ 90 × 0.9 = 81: some entries never go stale

        assertThat(validator.validate(p)).extracting(ConstraintViolation::getMessage)
                .containsExactly("ticket-cache.l2 needs a stale window: "
                        + "fresh-seconds × (1 + jitter) must be below ttl-seconds × (1 − jitter)");
    }

    @Test
    void jitterIsCappedAtHalf() {
        TicketCacheProperties p = new TicketCacheProperties();
        p.setJitter(0.6);
        p.getL1().setRefreshSeconds(5);    // keep the other two rules satisfied:
        p.getL2().setFreshSeconds(10);     // 5 < 30 × 0.4, and 10 × 1.6 < 90 × 0.4

        assertThat(validator.validate(p)).extracting(v -> v.getPropertyPath().toString())
                .containsExactly("jitter");
    }
}
