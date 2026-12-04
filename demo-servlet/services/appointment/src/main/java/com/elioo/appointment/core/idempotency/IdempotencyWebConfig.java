package com.elioo.appointment.core.idempotency;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import tools.jackson.databind.json.JsonMapper;

/**
 * Lets controller methods declare an {@link IdempotencyKey} parameter (P44), and provides the
 * {@link RequestFingerprint} built from the context's {@link JsonMapper}. A controller test that
 * reaches a route taking the key imports this class.
 */
@Configuration(proxyBeanMethods = false)
public class IdempotencyWebConfig implements WebMvcConfigurer {

    private final RequestFingerprint requestFingerprint;

    public IdempotencyWebConfig(JsonMapper jsonMapper) {
        this.requestFingerprint = new RequestFingerprint(jsonMapper);
    }

    @Bean
    public RequestFingerprint requestFingerprint() {
        return requestFingerprint;
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new IdempotencyKeyArgumentResolver(requestFingerprint));
    }
}
