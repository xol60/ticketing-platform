package com.ticketing.pricing.client;

import com.sun.net.httpserver.HttpServer;
import com.ticketing.pricing.config.ClientProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs against a real HTTP server, because what matters here is the JSON that
 * ticket-service really sends: the ticket sits inside {@code data}.
 */
@DisplayName("TicketValidationClient — getTicketSummary()")
class TicketValidationClientTest {

    private static final String TICKET_ID = "ticket-001";

    private HttpServer server;
    private TicketValidationClient client;
    private volatile int status = 200;
    private volatile String body;

    @BeforeEach
    void startTicketService() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tickets/" + TICKET_ID, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        var properties = new ClientProperties();
        properties.getTicketService().setUrl("http://127.0.0.1:" + server.getAddress().getPort());
        client = new TicketValidationClient(properties, CircuitBreakerRegistry.ofDefaults());
    }

    @AfterEach
    void stopTicketService() {
        server.stop(0);
    }

    @Test
    @DisplayName("reads the face price and event from inside data")
    void reads_the_ticket_inside_data() {
        body = """
                {"success":true,
                 "data":{"id":"ticket-001","eventId":"event-001","eventName":"Concert",
                         "section":"A","row":"1","seat":"1","status":"AVAILABLE",
                         "facePrice":112.00,"lockedPrice":null},
                 "timestamp":"2026-12-20T02:32:00Z"}""";

        TicketSummary ticket = client.getTicketSummary(TICKET_ID);

        assertThat(ticket.getFacePrice()).isEqualByComparingTo("112.00");
        assertThat(ticket.getEventId()).isEqualTo("event-001");
    }

    @Test
    @DisplayName("an answer without a ticket or without a price is an error, not a price of zero")
    void an_answer_without_a_price_is_an_error() {
        for (String incomplete : new String[] {
                "{\"success\":true}",
                "{\"success\":true,\"data\":{\"id\":\"ticket-001\",\"eventId\":\"event-001\"}}"}) {
            body = incomplete;
            assertThatThrownBy(() -> client.getTicketSummary(TICKET_ID))
                    .as(incomplete)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Invalid response");
        }
    }

    @Test
    @DisplayName("an unknown ticket is reported as not found")
    void an_unknown_ticket_is_not_found() {
        status = 404;
        body = "{\"success\":false,\"errorCode\":\"TICKET_NOT_FOUND\"}";

        assertThatThrownBy(() -> client.getTicketSummary(TICKET_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Ticket not found");
    }
}
