package com.ticketing.auth.controller;

import com.ticketing.auth.dto.request.LoginRequest;
import com.ticketing.auth.dto.request.RegisterRequest;
import com.ticketing.auth.dto.response.AuthResponse;
import com.ticketing.auth.dto.response.UserResponse;
import com.ticketing.auth.service.AuthService;
import com.ticketing.auth.service.IssuedTokens;
import com.ticketing.common.dto.ApiResponse;
import com.ticketing.common.http.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Slf4j
@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService        authService;
    private final AuthCookies        cookies;

    /**
     * POST /api/auth/register
     * Public — no JWT required.
     */
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<UserResponse> register(
            @Valid @RequestBody RegisterRequest request) {
        UserResponse user = authService.register(request);
        return ApiResponse.ok(user);
    }

    /**
     * POST /api/auth/login
     * Public — both tokens in HttpOnly cookies; the body carries user info only.
     */
    @PostMapping("/login")
    public ApiResponse<AuthResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        String ip         = resolveIp(httpRequest);
        String deviceInfo = httpRequest.getHeader("User-Agent");
        IssuedTokens issued = authService.login(request, ip, deviceInfo);
        return deliver(issued, httpResponse);
    }

    /**
     * POST /api/auth/refresh
     * Public — no body. The browser attaches the refresh-token cookie by itself;
     * the response replaces both cookies. No token appears in the body, so even
     * a script running in the page gains nothing portable by calling this.
     */
    @PostMapping("/refresh")
    public ApiResponse<AuthResponse> refresh(
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        String ip         = resolveIp(httpRequest);
        String deviceInfo = httpRequest.getHeader("User-Agent");
        IssuedTokens issued = authService.refresh(cookies.readRefresh(httpRequest), ip, deviceInfo);
        return deliver(issued, httpResponse);
    }

    /**
     * POST /api/auth/logout
     * Authenticated (via gateway X-User-Id header).
     * Revokes this device's refresh family and tells the browser to drop both
     * cookies. The access token itself is revoked by the gateway, which strips
     * it before forwarding, so authHeader is null on that path.
     */
    @PostMapping("/logout")
    public ApiResponse<Void> logout(
            @RequestHeader("X-User-Id")        String userId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        authService.logout(userId, extractBearer(authHeader), cookies.readRefresh(httpRequest));
        cookies.clear(httpResponse);
        return ApiResponse.ok(null);
    }

    /**
     * POST /api/auth/logout-all
     * Revokes ALL active sessions for the user.
     */
    @PostMapping("/logout-all")
    public ApiResponse<Void> logoutAll(
            @RequestHeader("X-User-Id") String userId,
            HttpServletResponse httpResponse) {
        authService.logoutAll(userId);
        cookies.clear(httpResponse);
        return ApiResponse.ok(null);
    }

    /**
     * GET /api/auth/me
     * Returns the authenticated user's profile.
     */
    @GetMapping("/me")
    public ApiResponse<UserResponse> me(
            @RequestHeader("X-User-Id") String userId) {
        return ApiResponse.ok(authService.getUser(userId));
    }

    // ── Internal endpoints (called by other services, not via Gateway) ────────

    /**
     * GET /auth/internal/users/{userId}
     * Called by internal services to look up a user — no auth check,
     * protected by network policy.
     */
    @GetMapping("/internal/users/{userId}")
    public ResponseEntity<UserResponse> getInternalUser(@PathVariable String userId) {
        try {
            return ResponseEntity.ok(authService.getUser(userId));
        } catch (Exception ex) {
            return ResponseEntity.notFound().build();
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Tokens into cookies, user info into the body. no-store keeps the
     * response, whose Set-Cookie headers carry live tokens, out of every cache.
     */
    private ApiResponse<AuthResponse> deliver(IssuedTokens issued, HttpServletResponse httpResponse) {
        cookies.write(httpResponse, issued);
        httpResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return ApiResponse.ok(issued.body());
    }

    /** X-Real-IP first: the gateway drops public addresses from X-Forwarded-For (see ClientIp). */
    private String resolveIp(HttpServletRequest request) {
        return ClientIp.resolve(
                request.getHeader(ClientIp.X_REAL_IP),
                request.getHeader(ClientIp.X_FORWARDED_FOR),
                request.getRemoteAddr());
    }

    private String extractBearer(String authHeader) {
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring(7);
        }
        return null;
    }
}
