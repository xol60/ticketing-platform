package com.ticketing.gateway.config;

import com.ticketing.gateway.cache.TokenGenCache;
import com.ticketing.gateway.security.RevocationStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which Redis each class talks to is decided once, at wiring time — never by the
 * key. A wrong wiring fails nothing: token_gen would simply land in the cache.
 * This pins it down. No Redis is needed: Lettuce connects on the first command.
 */
class SecurityRedisWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    RedisAutoConfiguration.class, RedisReactiveAutoConfiguration.class))
            .withUserConfiguration(SecurityRedisConfig.class, TokenGenCache.class, RevocationStore.class)
            .withPropertyValues(
                    "spring.data.redis.host=cache-host",
                    "spring.data.redis.port=6379",
                    "security-redis.host=security-host",
                    "security-redis.port=6380");

    @Test
    void securityStateGoesToTheSecurityInstance() {
        runner.run(ctx -> {
            var security = (LettuceConnectionFactory) ctx.getBean(SecurityRedis.class).connectionFactory();
            assertThat(security.getHostName()).isEqualTo("security-host");
            assertThat(security.getPort()).isEqualTo(6380);

            assertThat(factoryOf(ctx.getBean(TokenGenCache.class), "stringTemplate")).isSameAs(security);
            assertThat(factoryOf(ctx.getBean(RevocationStore.class), "redis")).isSameAs(security);
        });
    }

    @Test
    void mainRedisIsStillSpringBootsOwnFactory() {
        runner.run(ctx -> {
            // SecurityRedis is not a factory bean, so the auto-configured one — with
            // every spring.data.redis.* setting — is still built, and is the only one.
            assertThat(ctx).hasSingleBean(RedisConnectionFactory.class);
            var main = (LettuceConnectionFactory) ctx.getBean(RedisConnectionFactory.class);
            assertThat(main.getHostName()).isEqualTo("cache-host");
        });
    }

    private static Object factoryOf(Object bean, String templateField) {
        var template = (ReactiveRedisTemplate<?, ?>) ReflectionTestUtils.getField(bean, templateField);
        return template.getConnectionFactory();
    }
}
