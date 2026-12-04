package com.elioo.appointment.core.idempotency;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer;

import tools.jackson.databind.json.JsonMapper;

/**
 * Lets controller methods declare an {@link IdempotencyKey} parameter (P44), and provides the
 * {@link RequestFingerprint} built from the context's {@link JsonMapper}, which
 * {@link IdempotencyKeyArgumentResolver#from} also uses. A controller test that reaches a route
 * taking the key imports this class.
 */
@Configuration(proxyBeanMethods = false)
public class IdempotencyWebConfig implements WebFluxConfigurer {

    private final RequestFingerprint requestFingerprint;

    public IdempotencyWebConfig(JsonMapper jsonMapper) {
        this.requestFingerprint = new RequestFingerprint(jsonMapper);
    }

    @Bean
    public RequestFingerprint requestFingerprint() {
        return requestFingerprint;
    }

    @Override
    public void configureArgumentResolvers(ArgumentResolverConfigurer configurer) {
        configurer.addCustomResolver(new IdempotencyKeyArgumentResolver(requestFingerprint));
    }
}
