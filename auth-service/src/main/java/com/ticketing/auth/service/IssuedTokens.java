package com.ticketing.auth.service;

import com.ticketing.auth.dto.response.AuthResponse;

/**
 * What a login or refresh hands to the controller: the response body, and the
 * two raw tokens kept apart from it. The controller puts each token in an
 * HttpOnly cookie, so neither appears in JSON that JavaScript can read — not
 * even a script that calls /refresh itself.
 */
public record IssuedTokens(AuthResponse body, String accessToken, String refreshToken) {
}
