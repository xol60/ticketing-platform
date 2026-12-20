package com.ticketing.agent.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.ticketing.agent.config.AgentProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** One call is enough to make Ollama load a model of several gigabytes. */
class OllamaClientTest {

    private final AtomicInteger calls = new AtomicInteger();
    private final AgentProperties properties = new AgentProperties();
    private HttpServer ollama;

    @BeforeEach
    void startFakeOllama() throws IOException {
        ollama = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ollama.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        ollama.start();
        properties.getOllama().setBaseUrl("http://127.0.0.1:" + ollama.getAddress().getPort());
        properties.getOllama().getLlm().setModel("llm");
        properties.getOllama().getEmbedding().setModel("embedding");
    }

    @AfterEach
    void stopFakeOllama() {
        ollama.stop(0);
    }

    private void callBothModels() {
        OllamaClient client = new OllamaClient(properties);
        assertThatThrownBy(() -> client.embed("text", ""))
                .isInstanceOf(OllamaClient.OllamaException.class);
        assertThatThrownBy(() -> client.generateJson("s", "u", new ObjectMapper().createObjectNode()))
                .isInstanceOf(OllamaClient.OllamaException.class);
    }

    @Test
    void switchedOffItNeverCallsOllama() {
        properties.getOllama().setEnabled(false);
        callBothModels();
        assertThat(calls).hasValue(0);
    }

    @Test
    void switchedOnItDoes() {
        callBothModels();
        assertThat(calls).hasValue(2);
    }
}
