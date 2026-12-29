package com.ticketing.common.security;

import com.ticketing.common.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** Over real HTTP: the disguised paths must go through Tomcat's and Spring's own decoding. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdminRoleCheckTest {

    @Configuration
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class,
            JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class})
    @Import({AdminRoleCheck.class, GlobalExceptionHandler.class, Endpoints.class})
    static class App { }

    @RestController
    static class Endpoints {
        @GetMapping("/api/admin/orders/{id}")
        String oneOrder() { return "every buyer's order"; }

        @GetMapping("/api/admin")
        String root() { return "every buyer's order"; }

        @GetMapping("/api/orders")
        String myOrders() { return "my orders"; }

        @GetMapping("/api/administrators-guide")
        String guide() { return "public guide"; }
    }

    @LocalServerPort int port;

    private final HttpClient http = HttpClient.newHttpClient();

    @ParameterizedTest
    @ValueSource(strings = {"/api/admin/orders/1", "/api/admin", "/api/%61dmin/orders/1",
            "/api/admin;x/orders/1", "/%61pi;a=b/%61dmin;y=1/orders/1"})
    void anAdminEndpointNeedsTheAdminRoleHoweverItsPathIsWritten(String path) throws Exception {
        for (String role : new String[]{"USER", "EVENT_OWNER", "admin", null}) {
            HttpResponse<String> response = get(path, role);
            assertThat(response.statusCode()).as("%s as %s", path, role).isEqualTo(403);
            assertThat(response.body()).contains("FORBIDDEN").doesNotContain("every buyer");
        }
        assertThat(get(path, "ADMIN").body()).as("%s as ADMIN", path).isEqualTo("every buyer's order");
    }

    @Test
    void otherEndpointsNeedNoRole() throws Exception {
        assertThat(get("/api/orders", "USER").body()).isEqualTo("my orders");
        assertThat(get("/api/orders", null).body()).isEqualTo("my orders");
        assertThat(get("/api/administrators-guide", "USER").body()).isEqualTo("public guide");
    }

    private HttpResponse<String> get(String rawPath, String role) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + rawPath));
        if (role != null) request.header("X-User-Role", role);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
