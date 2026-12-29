package com.ticketing.auth.service;

import com.ticketing.auth.config.AuthProperties;
import com.ticketing.auth.config.SecurityRedis;
import com.ticketing.auth.domain.model.User;
import com.ticketing.auth.domain.repository.UserRepository;
import com.ticketing.auth.dto.request.LoginRequest;
import com.ticketing.auth.exception.AuthException;
import com.ticketing.auth.kafka.SecurityEventProducer;
import com.ticketing.auth.security.JwtTokenService;
import com.ticketing.auth.security.LoginAttemptStore;
import com.ticketing.auth.security.RefreshGraceStore;
import com.ticketing.auth.security.TokenGenerationStore;
import com.ticketing.auth.security.TokenRevocationStore;
import com.ticketing.common.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Password guessing, through the real transaction and a real Redis. The old
 * count was kept on the user row and rolled back with each failed login; a test
 * with mocks saw it on the object in memory and passed.
 */
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@Testcontainers
class LoginLockoutTest {

    private static final String RIGHT = "right";
    private static final String HOME  = "203.0.113.7";
    private static final String THIEF = "198.51.100.9";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /** Compares plain text, and counts how often it is asked. */
    static class CountingEncoder implements PasswordEncoder {
        final AtomicInteger checks = new AtomicInteger();
        @Override public String encode(CharSequence raw) { return raw.toString(); }
        @Override public boolean matches(CharSequence raw, String encoded) {
            checks.incrementAndGet();
            return encoded.contentEquals(raw);
        }
    }

    @Configuration
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, TransactionAutoConfiguration.class})
    @EntityScan(basePackageClasses = User.class)
    @EnableJpaRepositories(basePackageClasses = UserRepository.class)
    @Import({AuthService.class, AuthProperties.class, JwtTokenService.class, LoginAttemptStore.class,
            RefreshGraceStore.class, TokenGenerationStore.class, TokenRevocationStore.class})
    static class App {
        @Bean SecurityRedis securityRedis() {
            return new SecurityRedis(REDIS.getHost(), REDIS.getMappedPort(6379), Duration.ofSeconds(2));
        }
        @Bean CountingEncoder passwordEncoder() { return new CountingEncoder(); }
        @Bean SecurityEventProducer securityEventProducer() { return mock(SecurityEventProducer.class); }
    }

    @Autowired AuthService     authService;
    @Autowired UserRepository  users;
    @Autowired SecurityRedis   securityRedis;
    @Autowired CountingEncoder encoder;

    private User alice;

    @BeforeEach
    void aNewUser() {
        String name = "alice-" + UUID.randomUUID();
        alice = users.save(User.builder().email(name + "@example.com").username(name)
                .passwordHash(RIGHT).role(User.Role.USER).enabled(true).build());
        encoder.checks.set(0);
    }

    @Test
    void afterFiveWrongPasswordsEvenTheRightOneMustWait() {
        for (int i = 1; i <= 5; i++) {
            assertThat(login("wrong", THIEF)).as("guess %d", i).isEqualTo(ErrorCode.AUTH_INVALID_CREDENTIALS);
        }

        assertThat(login(RIGHT, THIEF)).isEqualTo(ErrorCode.AUTH_ACCOUNT_LOCKED);
        assertThat(encoder.checks).as("passwords checked").hasValue(5);
    }

    /** Otherwise anyone could keep a buyer out of a sale by typing wrong passwords. */
    @Test
    void theOwnerStillLogsInFromAnotherAddress() {
        for (int i = 0; i < 10; i++) login("wrong", THIEF);

        assertThat(login(RIGHT, HOME)).isNull();
    }

    @Test
    void theMessageSaysHowLongToWait() {
        for (int i = 0; i < 5; i++) login("wrong", THIEF);
        redis().expire(attempts(THIEF), Duration.ofSeconds(120));

        assertThat(refusal(RIGHT, THIEF)).hasMessageMatching(".*Try again in 1(19|20) seconds");
    }

    /** Trying again while locked must not push the end of the lock away. */
    @Test
    void aRefusedAttemptDoesNotLengthenTheWait() {
        for (int i = 0; i < 5; i++) login("wrong", THIEF);
        redis().expire(attempts(THIEF), Duration.ofSeconds(60));

        login("wrong", THIEF);

        assertThat(redis().getExpire(attempts(THIEF))).isLessThanOrEqualTo(60);
    }

    /** The old count stayed at 5 after the lock, so one more mistake locked again. */
    @Test
    void whenTheLockEndsTheCountStartsOver() throws InterruptedException {
        for (int i = 0; i < 5; i++) login("wrong", THIEF);
        assertThat(redis().getExpire(attempts(THIEF))).as("lock in seconds").isBetween(890L, 900L);
        redis().expire(attempts(THIEF), Duration.ofMillis(20));
        Thread.sleep(100);

        for (int i = 1; i <= 4; i++) {
            assertThat(login("wrong", THIEF)).as("guess %d", i).isEqualTo(ErrorCode.AUTH_INVALID_CREDENTIALS);
        }
        assertThat(login(RIGHT, THIEF)).isNull();
    }

    @Test
    void theRightPasswordForgetsEarlierMistakes() {
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 4; i++) login("wrong", HOME);
            assertThat(login(RIGHT, HOME)).as("round %d", round).isNull();
        }
    }

    @Test
    void guessesSentTogetherGetNoMoreThanFiveChecks() throws Exception {
        int guesses = 40;
        ExecutorService pool = Executors.newFixedThreadPool(guesses);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> all = new ArrayList<>();
        for (int i = 0; i < guesses; i++) {
            all.add(pool.submit(() -> {
                start.await();
                return login("wrong", THIEF);
            }));
        }
        start.countDown();
        for (Future<?> one : all) one.get();
        pool.shutdown();

        assertThat(encoder.checks).as("passwords checked").hasValue(5);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** @return why the login was refused, or null when it succeeded */
    private ErrorCode login(String password, String ip) {
        AuthException refusal = refusal(password, ip);
        return refusal == null ? null : refusal.getErrorCode();
    }

    private AuthException refusal(String password, String ip) {
        LoginRequest request = new LoginRequest();
        request.setEmailOrUsername(alice.getUsername());
        request.setPassword(password);
        try {
            authService.login(request, ip, "test");
            return null;
        } catch (AuthException e) {
            return e;
        }
    }

    private StringRedisTemplate redis() {
        return securityRedis.template();
    }

    private String attempts(String ip) {
        return "login_attempts:" + alice.getId() + ":" + ip;
    }
}
