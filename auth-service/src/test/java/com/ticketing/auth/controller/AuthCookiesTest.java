package com.ticketing.auth.controller;

import com.ticketing.auth.config.AuthProperties;
import com.ticketing.auth.dto.response.AuthResponse;
import com.ticketing.auth.service.IssuedTokens;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AuthCookiesTest {

    private final AuthProperties properties = new AuthProperties();
    private final AuthCookies cookies = new AuthCookies(properties);

    private static final IssuedTokens ISSUED =
            new IssuedTokens(AuthResponse.builder().build(), "jwt-value", "refresh-value");

    private static String cookieNamed(List<String> headers, String name) {
        return headers.stream().filter(h -> h.startsWith(name + "=")).findFirst().orElseThrow();
    }

    @Test
    void accessCookieGoesToEveryApiCallAndLivesFifteenMinutes() {
        var response = new MockHttpServletResponse();

        cookies.write(response, ISSUED);

        assertThat(cookieNamed(response.getHeaders("Set-Cookie"), "access_token"))
                .startsWith("access_token=jwt-value")
                .contains("Path=/api;")
                .contains("Max-Age=900")
                .contains("HttpOnly")
                .contains("Secure")
                .contains("SameSite=Strict");
    }

    @Test
    void refreshCookieGoesOnlyToAuthAndLivesSevenDays() {
        var response = new MockHttpServletResponse();

        cookies.write(response, ISSUED);

        assertThat(cookieNamed(response.getHeaders("Set-Cookie"), "refresh_token"))
                .startsWith("refresh_token=refresh-value")
                .contains("Path=/api/auth")
                .contains("Max-Age=604800")
                .contains("HttpOnly")
                .contains("SameSite=Strict");
    }

    @Test
    void secureFlagCanBeTurnedOffForLocalHttp() {
        properties.getCookie().setSecure(false);
        var response = new MockHttpServletResponse();

        cookies.write(response, ISSUED);

        assertThat(response.getHeaders("Set-Cookie")).noneMatch(h -> h.contains("Secure"));
    }

    @Test
    void clearExpiresBothCookiesOnTheirOwnPaths() {
        var response = new MockHttpServletResponse();

        cookies.clear(response);

        List<String> headers = response.getHeaders("Set-Cookie");
        assertThat(cookieNamed(headers, "access_token")).contains("Max-Age=0").contains("Path=/api;");
        assertThat(cookieNamed(headers, "refresh_token")).contains("Max-Age=0").contains("Path=/api/auth");
    }

    @Test
    void readsOnlyTheRefreshCookie() {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("access_token", "jwt"), new Cookie("refresh_token", "raw"));

        assertThat(cookies.readRefresh(request)).isEqualTo("raw");
        assertThat(cookies.readRefresh(new MockHttpServletRequest())).isNull();
    }
}
