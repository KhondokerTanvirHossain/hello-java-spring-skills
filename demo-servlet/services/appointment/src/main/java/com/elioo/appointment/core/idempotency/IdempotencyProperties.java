package com.elioo.appointment.core.idempotency;

import java.time.Duration;

import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.idempotency.*} (P44).
 *
 * @param ttl             how long a key is kept before it expires
 * @param cleanupInterval how often expired keys are deleted
 */
@ConfigurationProperties("elioo.idempotency")
@Validated
public record IdempotencyProperties(@NotNull Duration ttl, @NotNull Duration cleanupInterval) { }
