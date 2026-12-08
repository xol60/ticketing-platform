package com.ticketing.gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.cloud.gateway.filter.headers.XForwardedHeadersFilter;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the gateway passes downstream as the client's address, with the
 * trusted-proxies regex from the real application.yml.
 *
 * <p>nginx sends both {@code X-Real-IP} (always its TCP peer, overwriting any
 * value the client sent) and {@code X-Forwarded-For}. Gateway 4.3 keeps only the
 * {@code X-Forwarded-For} values that match trusted-proxies, so a public client
 * address is dropped there. {@code X-Real-IP} is not an X-Forwarded header and
 * passes unchanged, which is why services read it first
 * ({@code com.ticketing.common.http.ClientIp}).
 */
class ClientIpForwardingTest {

    private static final String NGINX = "172.19.0.11";
    private static final String PUBLIC_CLIENT = "203.0.113.7";

    private static XForwardedHeadersFilter filterWithTheRealTrustedProxies() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        String regex = env.getProperty("spring.cloud.gateway.server.webflux.trusted-proxies");
        assertThat(regex).isNotBlank();
        return new XForwardedHeadersFilter(regex);
    }

    /** The headers the gateway sends downstream for a request nginx forwarded. */
    private static HttpHeaders forwardedThroughNginx(String clientIp) throws Exception {
        MockServerHttpRequest request = MockServerHttpRequest.post("http://api-gateway:8090/api/auth/login")
                .remoteAddress(new InetSocketAddress(NGINX, 40000))
                .header("X-Real-IP", clientIp)
                .header("X-Forwarded-For", clientIp)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        return filterWithTheRealTrustedProxies().filter(request.getHeaders(), exchange);
    }

    @Test
    void aPublicClientAddressIsDroppedFromXForwardedForButKeptInXRealIp() throws Exception {
        HttpHeaders downstream = forwardedThroughNginx(PUBLIC_CLIENT);

        // Gateway 4.3 filters every X-Forwarded-For value through trusted-proxies:
        // the client's own address is not a proxy, so only nginx's survives.
        assertThat(downstream.getFirst("X-Forwarded-For")).isEqualTo(NGINX);
        assertThat(downstream.getFirst("X-Real-IP")).isEqualTo(PUBLIC_CLIENT);
    }

    @Test
    void aPrivateClientAddressSurvivesBoth() throws Exception {
        // Why a test from the host (client 172.19.0.1) once looked fine: a private
        // address happens to match the trusted-proxies regex.
        HttpHeaders downstream = forwardedThroughNginx("172.19.0.1");

        assertThat(downstream.getFirst("X-Forwarded-For")).isEqualTo("172.19.0.1," + NGINX);
        assertThat(downstream.getFirst("X-Real-IP")).isEqualTo("172.19.0.1");
    }
}
