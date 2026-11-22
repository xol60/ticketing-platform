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
    void jitterIsCappedAtHalf() {
        TicketCacheProperties p = new TicketCacheProperties();
        p.setJitter(0.6);
        p.getL1().setRefreshSeconds(5);    // keep the refresh rule satisfied

        assertThat(validator.validate(p)).extracting(v -> v.getPropertyPath().toString())
                .containsExactly("jitter");
    }
}
