package com.ticketing.auth.config;

import com.ticketing.auth.security.TokenGenerationStore;
import com.ticketing.auth.security.TokenRevocationStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which Redis each class talks to is decided once, at wiring time — never by the
 * key. A wrong wiring fails nothing: token_gen would simply land in the cache.
 * No Redis is needed: Lettuce connects on the first command.
 */
class SecurityRedisWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            // Binds spring.data.redis.* into RedisProperties, as in the running app.
            // Its own factory backs off: RedisConfig already declares one.
            .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
            .withUserConfiguration(RedisConfig.class, SecurityRedisConfig.class,
                    TokenGenerationStore.class, TokenRevocationStore.class)
            .withPropertyValues(
                    "spring.data.redis.host=cache-host",
                    "security-redis.host=security-host",
                    "security-redis.port=6380");

    @Test
    void securityStateGoesToTheSecurityInstance() {
        runner.run(ctx -> {
            var security = (LettuceConnectionFactory) ctx.getBean(SecurityRedis.class).connectionFactory();
            assertThat(security.getHostName()).isEqualTo("security-host");
            assertThat(security.getPort()).isEqualTo(6380);

            assertThat(factoryOf(ctx.getBean(TokenGenerationStore.class), "redis")).isSameAs(security);
            assertThat(factoryOf(ctx.getBean(TokenRevocationStore.class), "redisTemplate")).isSameAs(security);
        });
    }

    @Test
    void everythingElseStaysOnTheMainRedis() {
        runner.run(ctx -> {
            // The security template is not a bean, so injecting StringRedisTemplate
            // (as ReplicationConsistencyAspect does) can only reach the main Redis.
            assertThat(ctx).hasSingleBean(RedisConnectionFactory.class);
            assertThat(ctx).hasSingleBean(StringRedisTemplate.class);
            var main = (LettuceConnectionFactory) ctx.getBean(RedisConnectionFactory.class);
            assertThat(main.getHostName()).isEqualTo("cache-host");
            assertThat(ctx.getBean(StringRedisTemplate.class).getConnectionFactory()).isSameAs(main);
        });
    }

    private static Object factoryOf(Object bean, String templateField) {
        return ((StringRedisTemplate) ReflectionTestUtils.getField(bean, templateField)).getConnectionFactory();
    }
}
