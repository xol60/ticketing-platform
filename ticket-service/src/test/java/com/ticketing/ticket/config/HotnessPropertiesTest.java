package com.ticketing.ticket.config;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class HotnessPropertiesTest {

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
        assertThat(validator.validate(new HotnessProperties())).isEmpty();
    }

    @Test
    void exitThresholdMustBeBelowEnter() {
        HotnessProperties p = new HotnessProperties();
        p.setExitThreshold(50);   // equal to enter: no hysteresis

        Set<ConstraintViolation<HotnessProperties>> v = validator.validate(p);

        assertThat(v).extracting(ConstraintViolation::getMessage)
                .containsExactly("hotness.exit-threshold must be below hotness.enter-threshold");
    }

    @Test
    void windowMustBeWholeBuckets() {
        HotnessProperties p = new HotnessProperties();
        p.setWindowSeconds(65);

        Set<ConstraintViolation<HotnessProperties>> v = validator.validate(p);

        assertThat(v).extracting(ConstraintViolation::getMessage)
                .containsExactly("hotness.window-seconds must be a multiple of hotness.bucket-seconds");
    }
}
