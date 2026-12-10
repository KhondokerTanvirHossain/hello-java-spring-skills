package com.elioo.appointment.core.idempotency;

import java.time.Duration;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.idempotency.*} (P44).
 *
 * @param ttl             how long a key is kept before it expires
 * @param cleanupInterval how often expired keys are deleted
 * @param table           where the keys live, {@code <schema>.idempotency_key}: the service's own table by default,
 *                        {@code platform.idempotency_key} with tenancy (P51), whose key holds the tenant too. The name
 *                        goes into the store's SQL, so nothing else is taken.
 */
@ConfigurationProperties("elioo.idempotency")
@Validated
public record IdempotencyProperties(@NotNull Duration ttl, @NotNull Duration cleanupInterval,
        @DefaultValue("appointment.idempotency_key") @Pattern(regexp = "^[a-z_][a-z0-9_]*\\.idempotency_key$") String table) { }
