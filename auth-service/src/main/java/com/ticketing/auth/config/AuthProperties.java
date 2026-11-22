package com.ticketing.auth.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "auth")
public class AuthProperties {

    private Jwt jwt = new Jwt();
    private Token token = new Token();
    private Cookie cookie = new Cookie();

    @Data
    public static class Jwt {
        private String secret = "changeme_use_a_real_secret_in_production_256bits";
        private long   accessTokenExpirySeconds  = 900;      // 15 min
        private long   refreshTokenExpirySeconds = 604800;   // 7 days
        private String issuer = "ticketing-platform";
    }

    @Data
    public static class Token {
        /** How long to keep revocation records in Redis (seconds) */
        private long revocationTtlSeconds = 86400; // 24 h

        /**
         * For this long after a rotation, presenting the rotated token again
         * returns the same successor instead of minting another. Covers tabs that
         * refresh at the same moment, and a retry after a lost response.
         */
        private long reuseGraceSeconds = 60;
    }

    /**
     * The two cookies that carry the tokens. Both are HttpOnly: JavaScript
     * never sees either token. Paths are as the browser sees them, behind
     * nginx and the gateway, not this service's own /auth.
     */
    @Data
    public static class Cookie {
        /** Sent only to /api/auth/*: refresh and logout. */
        private String refreshName = "refresh_token";
        private String refreshPath = "/api/auth";

        /**
         * Sent with every API call. The gateway reads it, and removes it before
         * forwarding, so no service behind the gateway receives the raw JWT.
         * Must match gateway.jwt.cookie-name.
         */
        private String accessName = "access_token";
        private String accessPath = "/api";

        /**
         * Send only over HTTPS. Turn off only for local development over plain
         * http, where a browser may otherwise refuse to store the cookie.
         */
        private boolean secure = true;

        /** Strict: never sent on a request started by another site. */
        private String sameSite = "Strict";
    }
}
