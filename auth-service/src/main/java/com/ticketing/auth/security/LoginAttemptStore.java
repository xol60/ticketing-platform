package com.ticketing.auth.security;

import com.ticketing.auth.config.SecurityRedis;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Limits password guessing: {@link #MAX_ATTEMPTS} wrong passwords for an account
 * from one address, then that address must wait {@link #LOCK} for that account.
 *
 * <ul>
 *   <li><b>Per account and address.</b> Counting per account alone would let
 *       anyone lock a buyer out just before a sale, by typing wrong passwords.</li>
 *   <li><b>In Redis, not in the users table.</b> A failed login throws, which
 *       rolls its database transaction back, and the count with it. The key also
 *       expires by itself, so a lock that ends leaves no old count behind.</li>
 *   <li><b>Counted before the password is checked.</b> Guesses sent at the same
 *       moment would otherwise all read "not locked yet" and all be checked.</li>
 * </ul>
 * If Redis is down this throws and the login fails. It would fail anyway:
 * issuing a token reads {@link TokenGenerationStore} from the same instance.
 */
@Component
public class LoginAttemptStore {

    static final int      MAX_ATTEMPTS = 5;
    static final Duration LOCK         = Duration.ofMinutes(15);

    private static final String PREFIX = "login_attempts:";

    /**
     * KEYS[1]: the counter. ARGV: the maximum, the lock in ms. Returns 0 when the
     * guess may go on, else the ms left to wait. Redis runs a script alone, so of
     * two guesses at once only one can be the last allowed. A refused guess is not
     * counted and does not lengthen the wait.
     */
    private static final RedisScript<Long> TAKE = new DefaultRedisScript<>("""
            if tonumber(redis.call('GET', KEYS[1]) or '0') >= tonumber(ARGV[1]) then
              return math.max(redis.call('PTTL', KEYS[1]), 1)
            end
            redis.call('INCR', KEYS[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public LoginAttemptStore(SecurityRedis securityRedis) {
        this.redis = securityRedis.template();
    }

    /**
     * Counts one attempt. Call before checking the password.
     *
     * @return zero when the password may be checked, else how long to wait
     */
    public Duration take(String userId, String ipAddress) {
        Long wait = redis.execute(TAKE, List.of(key(userId, ipAddress)),
                String.valueOf(MAX_ATTEMPTS), String.valueOf(LOCK.toMillis()));
        return Duration.ofMillis(wait);
    }

    /** The password was right: earlier mistakes no longer count. */
    public void clear(String userId, String ipAddress) {
        redis.delete(key(userId, ipAddress));
    }

    private static String key(String userId, String ipAddress) {
        return PREFIX + userId + ":" + ipAddress;
    }
}
