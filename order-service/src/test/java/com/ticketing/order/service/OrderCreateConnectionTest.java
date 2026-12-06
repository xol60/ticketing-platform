package com.ticketing.order.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.order.client.EventValidationClient;
import com.ticketing.order.client.ReservationAccessClient;
import com.ticketing.order.config.ReplicationConsistencyAspect;
import com.ticketing.order.domain.model.Order;
import com.ticketing.order.domain.repository.OrderRepository;
import com.ticketing.order.dto.request.CreateOrderRequest;
import com.ticketing.order.kafka.OrderEventPublisher;
import com.ticketing.order.mapper.OrderMapper;
import com.ticketing.order.sse.OrderSseRegistry;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What {@code POST /api/orders} holds while it waits for the two guard calls
 * (ticket-service event-status, reservation-service promotion-check).
 *
 * <p>Seen in load run 7: at 100 orders/s the guard calls slowed from about 6 to
 * about 14 ms, and order-service's master pool (10 connections) ran out. Each
 * request held a connection for the whole wait, though it needs one only for
 * the insert.
 *
 * <p>The Spring proxies are real (transactions, and the aspect that sends a
 * buyer's next reads to master), so is Postgres with the service's own
 * migrations; the pool has {@value #POOL} connections. The guard clients are
 * mocks, so a test decides how long they take.
 */
@Testcontainers
@SpringBootTest(classes = OrderCreateConnectionTest.Pod.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE,
                properties = {
                        "spring.datasource.hikari.maximum-pool-size=" + OrderCreateConnectionTest.POOL,
                        // Hikari's lowest allowed wait for a free connection.
                        "spring.datasource.hikari.connection-timeout=250"})
class OrderCreateConnectionTest {

    static final int  POOL     = 2;
    static final int  BUYERS   = 8;
    /** How long each guard call takes in the slow test: longer than the pool wait (250 ms). */
    static final long GUARD_MS = 400;

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /** The order-service beans that take part in createOrder; the rest of the app is left out. */
    @Configuration
    @ImportAutoConfiguration({
            DataSourceAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            TransactionAutoConfiguration.class,
            AopAutoConfiguration.class})
    @EntityScan(basePackageClasses = Order.class)
    @EnableJpaRepositories(basePackageClasses = OrderRepository.class)
    @ComponentScan(basePackageClasses = OrderService.class)     // OrderService and its neighbours
    @Import(ReplicationConsistencyAspect.class)
    static class Pod {

        @Bean @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps() {
            return mock(ValueOperations.class);
        }

        /** One mock for both: OrderService's intent lock and the aspect's master-sticky key. */
        @Bean
        StringRedisTemplate redis(ValueOperations<String, String> valueOps) {
            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            when(redis.opsForValue()).thenReturn(valueOps);
            return redis;
        }

        @Bean EventValidationClient   eventStatus() { return mock(EventValidationClient.class); }
        @Bean ReservationAccessClient queue()       { return mock(ReservationAccessClient.class); }
        @Bean OrderEventPublisher     publisher()   { return mock(OrderEventPublisher.class); }
        @Bean OrderMapper             mapper()      { return mock(OrderMapper.class); }
        @Bean OrderSseRegistry        sse()         { return mock(OrderSseRegistry.class); }
        @Bean ObjectMapper            objectMapper(){ return new ObjectMapper(); }
        /** For TicketStatusCache: an empty cache, so no ticket is known to be taken. */
        @Bean CacheManager            cacheManager(){ return new ConcurrentMapCacheManager(); }

        @Bean(name = "guardCheckExecutor")
        ExecutorService guardCheckExecutor() {
            return Executors.newFixedThreadPool(2 * BUYERS);
        }
    }

    @Autowired OrderService                    orderService;
    @Autowired OrderRepository                 orderRepository;
    @Autowired HikariDataSource                pool;
    @Autowired EventValidationClient           eventStatus;
    @Autowired ReservationAccessClient         queue;
    @Autowired ValueOperations<String, String> valueOps;

    @BeforeEach
    void reset_() {
        orderRepository.deleteAll();
        reset(eventStatus, queue, valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
    }

    @Test
    void noConnectionIsHeldWhileTheGuardsWait() {
        List<Integer> inUseDuringGuard = new CopyOnWriteArrayList<>();
        when(eventStatus.isEventOpenForSales(anyString())).thenAnswer(call -> {
            inUseDuringGuard.add(pool.getHikariPoolMXBean().getActiveConnections());
            return true;
        });
        when(queue.isAllowedToPurchase(anyString(), anyString())).thenAnswer(call -> {
            inUseDuringGuard.add(pool.getHikariPoolMXBean().getActiveConnections());
            return true;
        });

        orderService.createOrder("user-1", "trace-1", request());

        assertThat(inUseDuringGuard)
                .as("connections in use while each guard call ran")
                .hasSize(2)
                .containsOnly(0);
        assertThat(orderRepository.count()).isEqualTo(1);
    }

    /**
     * Run 7 in small: guard calls slower than the pool's wait, more buyers than
     * connections. A request that waits for its guards with a connection in
     * hand makes the others wait for that connection, and they give up with
     * "Could not open JPA EntityManager for transaction".
     */
    @Test
    void slowGuardsDoNotRunThePoolOut() throws Exception {
        when(eventStatus.isEventOpenForSales(anyString())).thenAnswer(call -> {
            Thread.sleep(GUARD_MS);
            return true;
        });
        when(queue.isAllowedToPurchase(anyString(), anyString())).thenAnswer(call -> {
            Thread.sleep(GUARD_MS);
            return true;
        });

        ExecutorService buyers = Executors.newFixedThreadPool(BUYERS);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> checkouts = new ArrayList<>();
        try {
            for (int i = 0; i < BUYERS; i++) {
                String user = "user-" + i;
                checkouts.add(buyers.submit(() -> {
                    go.await();
                    return orderService.createOrder(user, "trace-" + user, request());
                }));
            }
            go.countDown();

            List<String> failures = new ArrayList<>();
            for (Future<?> checkout : checkouts) {
                try {
                    checkout.get(10, SECONDS);
                } catch (ExecutionException e) {
                    failures.add(e.getCause().getClass().getSimpleName() + ": " + e.getCause().getMessage());
                }
            }
            assertThat(failures).as(BUYERS + " buyers, " + POOL + " connections: checkouts that failed").isEmpty();
            assertThat(orderRepository.count()).isEqualTo(BUYERS);
        } finally {
            buyers.shutdownNow();
        }
    }

    /**
     * After placing an order the buyer reads it back (status page, SSE). The
     * replica may not have the row yet, so for 5 s that buyer's reads go to
     * master: {@link ReplicationConsistencyAspect} sets "master-sticky:{user}"
     * after a write transaction. Whatever opens the transaction must keep that.
     */
    @Test
    void theBuyersNextReadsStillGoToMaster() {
        when(eventStatus.isEventOpenForSales(anyString())).thenReturn(true);
        when(queue.isAllowedToPurchase(anyString(), anyString())).thenReturn(true);
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.addHeader("X-User-Id", "user-7");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(http));
        try {
            orderService.createOrder("user-7", "trace-7", request());
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        verify(valueOps).set("master-sticky:user-7", "1", Duration.ofSeconds(5));
    }

    private static CreateOrderRequest request() {
        CreateOrderRequest request = new CreateOrderRequest();
        request.setTicketId(UUID.randomUUID().toString());     // orders.ticket_id is varchar(36)
        request.setRequestedPrice(new BigDecimal("100.00"));
        return request;
    }
}
