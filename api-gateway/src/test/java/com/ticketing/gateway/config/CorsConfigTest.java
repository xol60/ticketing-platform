package com.ticketing.gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Binds the real application.yml the way Spring Boot does, and checks which
 * origins the gateway's CORS policy lets read credentialed responses.
 */
class CorsConfigTest {

    private CorsConfiguration bindCors(Map<String, Object> overrides) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        MutablePropertySources sources = env.getPropertySources();
        sources.addFirst(new org.springframework.core.env.MapPropertySource("test", overrides));
        List<PropertySource<?>> yaml = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        yaml.forEach(sources::addLast);

        // The prefix the gateway itself binds (Gateway 4.3 moved it under
        // spring.cloud.gateway.server.webflux), so the yml cannot drift from it.
        ConfigurationProperties binding = GlobalCorsProperties.class.getAnnotation(ConfigurationProperties.class);
        String prefix = binding.prefix().isEmpty() ? binding.value() : binding.prefix();
        return Binder.get(env)
                .bind(prefix + ".cors-configurations",
                        Bindable.mapOf(String.class, CorsConfiguration.class))
                .get()
                .get("/**");
    }

    @Test
    void defaultAllowsOnlyLocalOrigins() throws Exception {
        CorsConfiguration cors = bindCors(Map.of());

        assertThat(cors.checkOrigin("http://localhost")).isNotNull();
        assertThat(cors.checkOrigin("http://localhost:3000")).isNotNull();
        assertThat(cors.checkOrigin("http://127.0.0.1:5173")).isNotNull();

        assertThat(cors.checkOrigin("https://evil.example")).isNull();
        assertThat(cors.checkOrigin("http://localhost.evil.example")).isNull();
        assertThat(cors.getAllowCredentials()).isTrue();
    }

    @Test
    void envVariableReplacesTheList() throws Exception {
        CorsConfiguration cors = bindCors(Map.of(
                "GATEWAY_CORS_ALLOWED_ORIGINS", "https://app.example.com,https://admin.example.com"));

        assertThat(cors.checkOrigin("https://app.example.com")).isNotNull();
        assertThat(cors.checkOrigin("https://admin.example.com")).isNotNull();
        assertThat(cors.checkOrigin("http://localhost")).isNull();
    }
}
