package com.ticketing.common.http;

import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs against a real HTTP server on localhost, so what is checked is what the
 * services will see: real sockets, real timeouts, real status codes.
 */
class DownstreamTest {

    private static final String NAME = "ticket-service";

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();
    private volatile int status = 200;
    private volatile long delayMs = 0;
    private volatile CountDownLatch gate = new CountDownLatch(0);
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 128);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            try {
                gate.await(5, TimeUnit.SECONDS);
                if (delayMs > 0) Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"ok\":true}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        gate.countDown();
        server.stop(0);
        pool.shutdownNow();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Same shape as the services' configs.default, with a smaller window. */
    private static CircuitBreakerRegistry breakers() {
        return CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .ignoreExceptions(HttpClientErrorException.class)
                .build());
    }

    private Downstream downstream(CircuitBreakerRegistry breakers, int readTimeoutMs) {
        return new Downstream(NAME, baseUrl(), 500, readTimeoutMs, breakers);
    }

    private static String get(Downstream d) {
        return d.call(rc -> rc.get().uri("/x").retrieve().body(String.class));
    }

    @Test
    void serverFailuresOpenTheCircuitAndLaterCallsNeverLeaveTheProcess() {
        status = 500;
        CircuitBreakerRegistry breakers = breakers();
        Downstream d = downstream(breakers, 1000);

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> get(d)).isInstanceOf(HttpServerErrorException.class);
        }
        assertThat(breakers.circuitBreaker(NAME).getState()).isEqualTo(CircuitBreaker.State.OPEN);

        assertThatThrownBy(() -> get(d)).isInstanceOf(CallNotPermittedException.class);
        assertThat(hits.get()).as("open circuit must not reach the server").isEqualTo(10);
    }

    @Test
    void clientErrorsAreAnswersAndDoNotOpenTheCircuit() {
        status = 404;
        CircuitBreakerRegistry breakers = breakers();
        Downstream d = downstream(breakers, 1000);

        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> get(d)).isInstanceOf(HttpClientErrorException.NotFound.class);
        }
        assertThat(breakers.circuitBreaker(NAME).getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(hits.get()).isEqualTo(20);
    }

    /**
     * The connection pool must not be a hidden concurrency limit. With the
     * library default (5 per route) the sixth concurrent call queued for a
     * connection and, after the pool wait, failed. Here all 50 calls must be
     * at the server at the same moment, and all must succeed.
     */
    @Test
    void concurrentCallsAllReachTheServerWithoutQueueingForAConnection() throws Exception {
        gate = new CountDownLatch(1);                       // server holds every request
        Downstream d = downstream(breakers(), 5000);
        int concurrent = 50;

        List<Future<String>> calls = new ArrayList<>();
        for (int i = 0; i < concurrent; i++) calls.add(pool.submit(() -> get(d)));
        long deadline = System.currentTimeMillis() + 3000;
        while (hits.get() < concurrent && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertThat(hits.get()).as("every call is on its own connection at once").isEqualTo(concurrent);

        gate.countDown();
        for (Future<String> call : calls) assertThat(call.get(5, TimeUnit.SECONDS)).contains("ok");
    }

    @Test
    void responseTimeoutCutsASlowCall() {
        delayMs = 1500;
        Downstream d = downstream(breakers(), 200);

        long start = System.nanoTime();
        assertThatThrownBy(() -> get(d)).isInstanceOf(ResourceAccessException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1000));
    }

    /**
     * 10.255.255.1 is non-routable: depending on the network, the SYN is either
     * dropped (the case the connect timeout exists for) or refused at once.
     * Either way the call must be over quickly — before the fix it waited for the
     * library default of 3 minutes, or the OS giving up, whichever came first.
     */
    @Test
    void connectTimeoutBoundsAnUnreachableHost() {
        Downstream d = new Downstream(NAME, "http://10.255.255.1:81", 300, 1000, breakers());

        long start = System.nanoTime();
        assertThatThrownBy(() -> get(d)).isInstanceOf(ResourceAccessException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    }

    /**
     * The services configure only {@code configs.default}. This pins down that a
     * named instance nobody configured explicitly does inherit it — otherwise
     * every Downstream would silently run on library defaults (window 100,
     * every 4xx counted as a failure).
     */
    @Test
    void configsDefaultAppliesToEveryNamedInstance() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(CircuitBreakerAutoConfiguration.class))
                .withPropertyValues(
                        "resilience4j.circuitbreaker.configs.default.sliding-window-size=20",
                        "resilience4j.circuitbreaker.configs.default.minimum-number-of-calls=10",
                        "resilience4j.circuitbreaker.configs.default.ignore-exceptions[0]="
                                + HttpClientErrorException.class.getName())
                .run(ctx -> {
                    CircuitBreaker cb = ctx.getBean(CircuitBreakerRegistry.class).circuitBreaker(NAME);
                    assertThat(cb.getCircuitBreakerConfig().getSlidingWindowSize()).isEqualTo(20);
                    assertThat(cb.getCircuitBreakerConfig().getMinimumNumberOfCalls()).isEqualTo(10);
                    assertThat(cb.getCircuitBreakerConfig().getIgnoreExceptionPredicate()
                            .test(new HttpClientErrorException(org.springframework.http.HttpStatus.NOT_FOUND)))
                            .isTrue();
                });
    }
}
