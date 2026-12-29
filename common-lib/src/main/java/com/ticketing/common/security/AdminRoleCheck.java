package com.ticketing.common.security;

import com.ticketing.common.exception.ErrorCode;
import com.ticketing.common.exception.TicketingException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Lets only the ADMIN role reach {@code /api/admin/**}, in every service that
 * scans {@code com.ticketing.common}.
 *
 * <p>The gateway checks this too. This is the second lock: one mistake in the
 * gateway's path rules must not be enough to read every order and user.
 *
 * <p>It looks at the pattern of the controller method Spring has already chosen,
 * not at the request's path. The same endpoint can be written many ways
 * ({@code /api/%61dmin/orders}, {@code /api/admin;x/orders}), and comparing the
 * text is how such a request once got past the gateway. The chosen method's own
 * pattern is always {@code /api/admin/...}.
 *
 * <p>It trusts {@code X-User-Role}, which the gateway sets from the token and
 * overwrites if the client sent one. It does not stop someone who can reach a
 * service directly and writes the header themselves; only nginx is published.
 */
@Component
public class AdminRoleCheck implements HandlerInterceptor, WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(AdminRoleCheck.class);

    static final String ROLE_HEADER = "X-User-Role";
    static final String ADMIN       = "ADMIN";

    private static final String ADMIN_ROOT = "/api/admin";

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!isAdminEndpoint(pattern) || ADMIN.equals(request.getHeader(ROLE_HEADER))) {
            return true;
        }
        log.warn("Refused {} {}: role={} userId={}", request.getMethod(), pattern,
                request.getHeader(ROLE_HEADER), request.getHeader("X-User-Id"));
        throw new TicketingException(ErrorCode.FORBIDDEN, "Admin role required");   // 403, GlobalExceptionHandler
    }

    private static boolean isAdminEndpoint(Object pattern) {
        String path = String.valueOf(pattern);
        return path.equals(ADMIN_ROOT) || path.startsWith(ADMIN_ROOT + "/");
    }
}
