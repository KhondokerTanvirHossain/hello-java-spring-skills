package com.elioo.gateway.auth;

import java.time.Duration;

import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The auth side of the gateway (P49) that every system has: which provider, the Firebase project, and the
 * budgets of the calls to the auth server (introspection; the token endpoint, which web sign-in and its
 * refreshes use). Keycloak's own values are {@code KeycloakProperties}, bound only on Keycloak systems.
 */
@ConfigurationProperties("elioo.gateway.auth")
@Validated
public record AuthProperties(
        @NotNull Provider provider,
        Firebase firebase,
        @DefaultValue Introspection introspection,
        @DefaultValue TokenEndpoint tokenEndpoint) {

    public enum Provider { KEYCLOAK, FIREBASE }

    public record Firebase(String projectId) {}

    /** One call's time budget and the pool behind it (P36: sized from the environment). */
    public interface Budget {
        Duration connectTimeout();

        Duration responseTimeout();

        int maxConnections();

        Duration pendingAcquireTimeout();

        int pendingAcquireMaxCount();
    }

    /** The budget for one introspection call and the pool behind it. */
    public record Introspection(
            @DefaultValue("300ms") Duration connectTimeout,
            @DefaultValue("1s") Duration responseTimeout,
            @DefaultValue("200") int maxConnections,
            @DefaultValue("500ms") Duration pendingAcquireTimeout,
            @DefaultValue("1000") int pendingAcquireMaxCount) implements Budget {}

    /**
     * The budget for one call to the token endpoint (the sign-in's code exchange, a session's refresh) and
     * the pool behind it. All of it fits well inside the 5 s refresh lock, so a refresh never outlives it.
     */
    public record TokenEndpoint(
            @DefaultValue("300ms") Duration connectTimeout,
            @DefaultValue("2s") Duration responseTimeout,
            @DefaultValue("50") int maxConnections,
            @DefaultValue("500ms") Duration pendingAcquireTimeout,
            @DefaultValue("200") int pendingAcquireMaxCount) implements Budget {}
}
