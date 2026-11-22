package com.ticketing.auth.dto.response;

import lombok.Builder;
import lombok.Data;

/**
 * Body of login and refresh. Holds no token at all, on purpose: both are set as
 * HttpOnly cookies. A token in this body would be readable by any script in
 * the page, which could call /refresh and carry the result away.
 */
@Data
@Builder
public class AuthResponse {
    /** When the access cookie expires, in seconds from now. */
    private long   accessTokenExpiresIn;
    private String userId;
    private String username;
    private String role;
}
