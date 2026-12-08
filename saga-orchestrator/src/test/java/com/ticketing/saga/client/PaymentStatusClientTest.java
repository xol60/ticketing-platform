package com.ticketing.saga.client;

import com.sun.net.httpserver.HttpServer;
import com.ticketing.saga.client.PaymentStatusClient.PaymentView;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The client against a small HTTP server answering as payment-service does:
 * the real HTTP stack, JSON reading, and how each kind of answer comes back.
 */
class PaymentStatusClientTest {

    /** payment-service's PaymentResponse as GET /internal/payments/{orderId} sends it. */
    private static final String PAYMENT_JSON = """
            {"id":"7674a8be-d6d5-4c52-99a2-bc006f6b1947","orderId":"order-1",\
            "userId":"2ada55e3-f7b1-46ac-8c8c-c0b7f1748319","ticketId":"85aecdd4-14b7-461e-8c42-7ef5ba782bba",\
            "amount":100.00,"status":"SUCCESS","paymentReference":"PAY-721D0639","failureReason":null,\
            "attemptCount":1,"createdAt":"2026-12-08T13:43:12.485619Z","updatedAt":"2026-12-08T13:43:12.489573Z"}""";

    HttpServer server;
    volatile int    answerStatus;
    volatile String answerBody;
    volatile String askedPath;
    PaymentStatusClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            askedPath = exchange.getRequestURI().getPath();
            byte[] body = answerBody == null ? new byte[0] : answerBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(answerStatus, body.length == 0 ? -1 : body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        client = new PaymentStatusClient("http://127.0.0.1:" + server.getAddress().getPort(),
                300, 1000, CircuitBreakerRegistry.ofDefaults());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void aPaymentIsReadFromPaymentServicesJson() {
        answerStatus = 200;
        answerBody = PAYMENT_JSON;

        Optional<PaymentView> payment = client.find("order-1");

        assertThat(askedPath).isEqualTo("/internal/payments/order-1");
        assertThat(payment).hasValueSatisfying(p -> {
            assertThat(p.status()).isEqualTo("SUCCESS");
            assertThat(p.paymentReference()).isEqualTo("PAY-721D0639");
            assertThat(p.failureReason()).isNull();
            assertThat(p.attemptCount()).isEqualTo(1);
            assertThat(p.amount()).isEqualByComparingTo("100.00");
        });
    }

    @Test
    void noPaymentForTheOrderIsEmpty() {
        answerStatus = 404;

        assertThat(client.find("order-1")).isEmpty();
    }

    @Test
    void aServerErrorIsEmpty() {
        answerStatus = 500;
        answerBody = "{\"error\":\"boom\"}";

        assertThat(client.find("order-1")).isEmpty();
    }

    @Test
    void anUnreachablePaymentServiceIsEmpty() {
        server.stop(0);

        assertThat(client.find("order-1")).isEmpty();
    }
}
