package com.ticketing.common.http;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ConnectionClosedException;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import javax.net.ssl.SSLException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.function.Function;

/**
 * One downstream service as a caller sees it: an HTTP client whose timeouts
 * actually take effect, with every call passing through a circuit breaker.
 *
 * <pre>
 *   call(...) ─▶ CircuitBreaker ─▶ HTTP pool ─▶ downstream
 *               (is it worth     (connect / response
 *                trying at all)   timeouts)
 * </pre>
 *
 * <p>What this deliberately does NOT do is decide what a failure means. Every
 * exception — including {@code CallNotPermittedException} from an open circuit —
 * reaches the caller unchanged, and the caller keeps its own policy: fail open
 * where the check is advisory, fail closed where it guards money. Those are
 * business decisions, not transport ones, so they stay next to the business code.
 *
 * <p><b>No bulkhead, on purpose.</b> A down or hung service is already handled:
 * the timeouts end each call, and the circuit opens. The only case a bulkhead
 * adds is a service that is slow but still answering — and there it rejects
 * calls that would have succeeded. These calls are steps inside a user's
 * request, so a rejection mid-flow wastes the work already done and hands the
 * user an error. Overload is shed at the edge (gateway rate limit, the
 * reservation queue) before any work starts.
 *
 * <p>Circuit-breaker settings come from the service's
 * {@code resilience4j.circuitbreaker.*} configuration; {@code name} picks the
 * instance, and an instance with no block of its own takes {@code configs.default}.
 */
public final class Downstream {

    /**
     * Connections this client may hold open to the downstream at once. Matched
     * to Tomcat's default 200 request threads, so a request thread never has to
     * wait for a connection. A smaller pool would be a bulkhead in disguise: the
     * library default of 5 queued every sixth concurrent call. Connections are
     * opened on demand, so an idle service holds few of them.
     */
    static final int MAX_CONNECTIONS = 200;

    /**
     * How long a call may wait to borrow a pooled connection. With the pool as
     * wide as the request threads it should never wait; this only bounds the
     * case where other threads (Kafka consumers, executors) push it past 200.
     */
    private static final Timeout POOL_WAIT = Timeout.ofMilliseconds(250);

    /**
     * A pooled connection idle longer than this is checked before reuse. When the
     * downstream restarts, every kept-alive connection to the old process is dead;
     * without the check, the next request on each one fails.
     */
    private static final TimeValue VALIDATE_AFTER_IDLE = TimeValue.ofSeconds(2);

    private final RestClient restClient;
    private final CircuitBreaker circuitBreaker;

    public Downstream(String name, String baseUrl, int connectTimeoutMs, int readTimeoutMs,
                      CircuitBreakerRegistry circuitBreakers) {
        this.circuitBreaker = circuitBreakers.circuitBreaker(name);
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(new HttpComponentsClientHttpRequestFactory(
                        httpClient(connectTimeoutMs, readTimeoutMs)))
                .build();
    }

    /**
     * Runs one HTTP exchange under the circuit breaker.
     *
     * <p>Keep only the exchange inside {@code exchange}. Validation of the body
     * belongs outside: an empty payload is the downstream answering, not the
     * downstream being down, and must not count against the circuit.
     */
    public <T> T call(Function<RestClient, T> exchange) {
        return circuitBreaker.executeSupplier(() -> exchange.apply(restClient));
    }

    static CloseableHttpClient httpClient(int connectTimeoutMs, int readTimeoutMs) {
        var pool = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        // The TCP handshake. Left unset, httpclient5 waits 3 minutes.
                        .setConnectTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                        .setValidateAfterInactivity(VALIDATE_AFTER_IDLE)
                        .build())
                // Library default is 5 per route, 25 total. One client talks to
                // one host, so per-route and total are the same number.
                .setMaxConnPerRoute(MAX_CONNECTIONS)
                .setMaxConnTotal(MAX_CONNECTIONS)
                .build();

        return HttpClients.custom()
                .setConnectionManager(pool)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(POOL_WAIT)
                        .setResponseTimeout(Timeout.ofMilliseconds(readTimeoutMs))
                        .build())
                .setRetryStrategy(transportRetryOnly())
                .build();
    }

    /**
     * One immediate retry, and only for a request that died on the wire — a
     * reused connection the other side had already closed.
     *
     * <p>The library default also retries 429 and 503 after sleeping a second.
     * Against a single instance that is the same server asked the same question
     * a second later, while the caller's thread sits idle. The exceptions listed
     * are the library's own "do not retry" set: a refused connection or a
     * timeout says the service is down or slow, and asking again at once only
     * doubles the wait.
     */
    private static DefaultHttpRequestRetryStrategy transportRetryOnly() {
        return new DefaultHttpRequestRetryStrategy(
                1,
                TimeValue.ZERO_MILLISECONDS,
                List.of(InterruptedIOException.class,
                        UnknownHostException.class,
                        ConnectException.class,
                        ConnectionClosedException.class,
                        NoRouteToHostException.class,
                        SSLException.class),
                List.of()) { };
    }
}
