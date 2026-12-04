package com.elioo.appointment.core.idempotency;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Idempotency-Key (P44): {@code elioo.idempotency.*} and the background expiry of old keys. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(IdempotencyProperties.class)
public class IdempotencyConfig {

    @Bean
    public IdempotencyKeyExpiry idempotencyKeyExpiry(IdempotencyStore idempotencyStore, IdempotencyProperties properties) {
        return new IdempotencyKeyExpiry(idempotencyStore, properties.cleanupInterval());
    }
}
