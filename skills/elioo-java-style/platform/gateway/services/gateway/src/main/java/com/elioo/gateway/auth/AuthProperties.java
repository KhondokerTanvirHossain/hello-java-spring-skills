package com.elioo.gateway.auth;

import java.time.Duration;

import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The auth side of the gateway (P49) that every system has: which provider, the Firebase project, and the
 * introspection budget. Keycloak's own values are {@code KeycloakProperties}, bound only on Keycloak systems.
 */
@ConfigurationProperties("elioo.gateway.auth")
@Validated
public record AuthProperties(
        @NotNull Provider provider,
        Firebase firebase,
        @DefaultValue Introspection introspection) {

    public enum Provider { KEYCLOAK, FIREBASE }

    public record Firebase(String projectId) {}

    /** The budget for one introspection call and the pool behind it (P36: sized from the environment). */
    public record Introspection(
            @DefaultValue("300ms") Duration connectTimeout,
            @DefaultValue("1s") Duration responseTimeout,
            @DefaultValue("200") int maxConnections,
            @DefaultValue("500ms") Duration pendingAcquireTimeout,
            @DefaultValue("1000") int pendingAcquireMaxCount) {}
}
