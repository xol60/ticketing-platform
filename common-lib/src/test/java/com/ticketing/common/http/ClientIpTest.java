package com.ticketing.common.http;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIpTest {

    @Test
    void xRealIpWinsOverAForgedXForwardedFor() {
        // nginx: X-Real-IP = its TCP peer; X-Forwarded-For = whatever the client
        // sent, with the peer appended.
        assertThat(ClientIp.resolve("198.51.100.20", "203.0.113.7, 198.51.100.20", "172.19.0.9"))
                .isEqualTo("198.51.100.20");
    }

    @Test
    void withoutXRealIpTheFirstXForwardedForEntryIsUsed() {
        assertThat(ClientIp.resolve(null, " 203.0.113.7 , 10.0.0.5", "172.19.0.9"))
                .isEqualTo("203.0.113.7");
    }

    @Test
    void withoutEitherHeaderTheSocketAddressIsUsed() {
        assertThat(ClientIp.resolve(" ", "", "172.19.0.9")).isEqualTo("172.19.0.9");
    }

    @Test
    void nothingKnownGivesUnknown() {
        assertThat(ClientIp.resolve(null, null, null)).isEqualTo("unknown");
    }

    @Test
    void xRealIpIsTrimmed() {
        assertThat(ClientIp.resolve("  198.51.100.20 ", null, null)).isEqualTo("198.51.100.20");
    }
}
