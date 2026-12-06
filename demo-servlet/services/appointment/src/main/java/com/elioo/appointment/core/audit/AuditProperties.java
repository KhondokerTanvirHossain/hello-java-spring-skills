package com.elioo.appointment.core.audit;

import jakarta.validation.constraints.NotBlank;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.audit.*}, set in {@code messaging.properties}. With {@code enabled=false} (the default
 * there) no audit event is written.
 *
 * @param enabled        whether audit events are written to the outbox
 * @param topic          {@code <service>.audit.v1}
 * @param serviceVersion the running version, on every event
 */
@ConfigurationProperties("elioo.audit")
@Validated
public record AuditProperties(boolean enabled, @NotBlank String topic, @NotBlank String serviceVersion) {
}
