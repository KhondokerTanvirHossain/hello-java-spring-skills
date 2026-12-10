package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.auth.keycloak.KeycloakProperties;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class TenantClientRegistrationsTest {

    private static final URI ISSUER = URI.create("http://auth.localhost:58081/realms/shared");
    private static final URI BASE = URI.create("https://app.example");

    private final TenantDirectory directory = new TenantDirectory(new SimpleMeterRegistry());
    private final TenantClientRegistrations registrations = new TenantClientRegistrations(
            new KeycloakProperties(ISSUER, URI.create("http://keycloak:8080"), "gateway", "secret", BASE),
            KeycloakEndpoints.of(ISSUER, URI.create("http://keycloak:8080")), directory,
            new RouteGroups(List.of(new RouteGroup("staff", TenantMode.REALM, false, true, List.of(),
                    List.of("/api/**"))), BASE));

    private void put(String id, String realm) {
        String json = "{\"id\":\"" + id + "\",\"status\":\"active\",\"modes\":[\"realm\"],\"identity\":{\"realm\":\""
                + realm + "\",\"organizationId\":null,\"clientIds\":[]},\"hosts\":[],"
                + "\"updatedAt\":\"2026-12-08T09:30:00Z\"}";
        directory.apply(id, json.getBytes(StandardCharsets.UTF_8));
        directory.markCaughtUp();
    }

    @Test
    void tenantRealmGetsItsRegistration() {
        put("acme", "t-acme");

        assertThat(registrations.findByRegistrationId("tenant-acme").block()).isNotNull();
    }

    @Test
    void tenantRegistrationNeverPointsAtTheSharedRealm() {
        put("acme", "shared");

        assertThat(registrations.findByRegistrationId("tenant-acme").blockOptional()).isEmpty();
        assertThat(TenantClientRegistrations.signsInByRealm(directory.bySlug("acme").orElseThrow(), directory,
                "shared")).isFalse();
    }
}
