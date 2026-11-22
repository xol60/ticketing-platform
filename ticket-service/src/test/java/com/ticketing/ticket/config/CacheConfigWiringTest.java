package com.ticketing.ticket.config;

import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Policy;
import com.ticketing.ticket.cache.TicketReadThrough;
import com.ticketing.ticket.client.PricingClient;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The real CacheConfig in a Spring context: the CacheManager is built from
 * beans that the cache itself proxies (PricingClient), without a cycle, and
 * every region refreshes before it expires.
 */
@SpringJUnitConfig(CacheConfigWiringTest.Wiring.class)
@TestPropertySource(properties = {
        "clients.pricing-service.url=http://127.0.0.1:1",   // nothing listens: calls fail fast
        "ticket-cache.l1.ttl-seconds=30",
        "ticket-cache.l1.refresh-seconds=20"
})
class CacheConfigWiringTest {

    @Configuration
    @EnableConfigurationProperties({ ClientProperties.class, TicketCacheProperties.class })
    @Import({ CacheConfig.class, PricingClient.class })
    static class Wiring {
        @Bean
        CircuitBreakerRegistry circuitBreakerRegistry() {
            return CircuitBreakerRegistry.ofDefaults();
        }

        @Bean
        TicketReadThrough ticketReadThrough() {
            return mock(TicketReadThrough.class);
        }
    }

    @Autowired CacheManager  cacheManager;
    @Autowired PricingClient pricingClient;

    @Test
    void pricingClientIsStillProxiedByTheCache() {
        assertThat(AopUtils.isAopProxy(pricingClient)).isTrue();
    }

    @Test
    void everyRegionRefreshesAndHasAJitteredLifetime() {
        for (String region : List.of(CacheConfig.TICKETS, CacheConfig.TICKETS_EVENT, CacheConfig.EVENT_MULTIPLIER)) {
            var nativeCache = ((CaffeineCache) cacheManager.getCache(region)).getNativeCache();
            assertThat(nativeCache).as(region).isInstanceOf(LoadingCache.class);

            Policy<Object, Object> policy = nativeCache.policy();
            assertThat(policy.refreshAfterWrite()).as(region)
                    .hasValueSatisfying(r -> assertThat(r.getRefreshesAfter()).isEqualTo(Duration.ofSeconds(20)));
            assertThat(policy.expireAfterWrite()).as(region).isEmpty();       // no fixed lifetime...
            assertThat(policy.expireVariably()).as(region).isPresent();       // ...a jittered one per entry
        }
    }

    @Test
    void theMultiplierReloadThrowsWhenPricingIsDownSoTheOldValueStays() {
        assertThatThrownBy(() -> pricingClient.fetchMultiplier("event-1"))
                .isInstanceOf(Exception.class);
    }
}
