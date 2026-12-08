package com.ticketing.common.http;

/**
 * The client's IP address, as the services behind nginx and the gateway can see it.
 *
 * <p>Order, most trusted first:
 * <ol>
 *   <li>{@code X-Real-IP}. nginx sets it on every {@code /api} location to its TCP
 *       peer ({@code $remote_addr}), replacing any value the client sent, so it
 *       cannot be forged through nginx. The gateway passes it on unchanged.</li>
 *   <li>The first {@code X-Forwarded-For} entry, for requests that did not come
 *       through nginx (tests, a gateway port opened in the dev compose). The client
 *       can write anything there, so it is only a fallback. Through nginx it is
 *       also not reliable: since Gateway 4.3 the gateway drops every entry that
 *       does not match its trusted-proxies regex, which removes public client
 *       addresses and leaves nginx's own.</li>
 *   <li>The socket's peer address.</li>
 * </ol>
 *
 * <p>Anyone who can reach the gateway or a service directly, bypassing nginx,
 * can still send any {@code X-Real-IP}; in the base compose neither is published.
 */
public final class ClientIp {

    public static final String X_REAL_IP       = "X-Real-IP";
    public static final String X_FORWARDED_FOR = "X-Forwarded-For";

    private ClientIp() {}

    /**
     * @param realIp       the {@code X-Real-IP} header, or null
     * @param forwardedFor the {@code X-Forwarded-For} header, or null
     * @param remoteAddr   the socket's peer address, or null
     * @return the client's address, or {@code "unknown"} when none is known
     */
    public static String resolve(String realIp, String forwardedFor, String remoteAddr) {
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0].trim();
        }
        if (remoteAddr != null && !remoteAddr.isBlank()) {
            return remoteAddr;
        }
        return "unknown";
    }
}
