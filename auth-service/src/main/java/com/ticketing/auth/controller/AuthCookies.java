package com.ticketing.auth.controller;

import com.ticketing.auth.config.AuthProperties;
import com.ticketing.auth.service.IssuedTokens;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Reads and writes the two token cookies.
 *
 * <ul>
 *   <li>HttpOnly — {@code document.cookie} does not show them, so an injected
 *       script cannot copy a token out of the page.</li>
 *   <li>Secure — sent over HTTPS only (configurable for local http).</li>
 *   <li>SameSite=Strict — not sent on any request another site starts.</li>
 *   <li>Path — access_token under /api (every API call), refresh_token under
 *       /api/auth only (refresh and logout).</li>
 * </ul>
 *
 * Each cookie lives exactly as long as its token, so an expired token is not
 * sent at all: the request arrives without it and gets a clean 401.
 */
@Component
@RequiredArgsConstructor
public class AuthCookies {

    private final AuthProperties properties;

    /** The raw refresh token the browser sent, or null. */
    public String readRefresh(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String name = properties.getCookie().getRefreshName();
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    /** Hands both tokens to the browser. */
    public void write(HttpServletResponse response, IssuedTokens issued) {
        AuthProperties.Cookie config = properties.getCookie();
        AuthProperties.Jwt jwt = properties.getJwt();
        add(response, build(config.getAccessName(), issued.accessToken(), config.getAccessPath(),
                Duration.ofSeconds(jwt.getAccessTokenExpirySeconds())));
        add(response, build(config.getRefreshName(), issued.refreshToken(), config.getRefreshPath(),
                Duration.ofSeconds(jwt.getRefreshTokenExpirySeconds())));
    }

    /**
     * Makes the browser drop both cookies (Max-Age=0). Script cannot do this
     * itself: an HttpOnly cookie is invisible to it.
     */
    public void clear(HttpServletResponse response) {
        AuthProperties.Cookie config = properties.getCookie();
        add(response, build(config.getAccessName(), "", config.getAccessPath(), Duration.ZERO));
        add(response, build(config.getRefreshName(), "", config.getRefreshPath(), Duration.ZERO));
    }

    private static void add(HttpServletResponse response, ResponseCookie cookie) {
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private ResponseCookie build(String name, String value, String path, Duration maxAge) {
        AuthProperties.Cookie config = properties.getCookie();
        return ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(config.isSecure())
                .sameSite(config.getSameSite())
                .path(path)
                .maxAge(maxAge)
                .build();
    }
}
