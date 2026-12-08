package com.elioo.gateway.route;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.elioo.gateway.auth.keycloak.KnownRealms;

class AuthHostAllowlistTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "/realms/demo/protocol/openid-connect/auth",
        "/realms/demo/protocol/openid-connect/token",
        "/realms/demo/protocol/openid-connect/logout",
        "/realms/demo/protocol/openid-connect/certs",
        "/realms/demo/protocol/openid-connect/userinfo",
        "/realms/demo/.well-known/openid-configuration",
        "/realms/demo/login-actions/authenticate",
        "/realms/demo/broker/google/endpoint",
        "/resources/x/login/style.css"
    })
    void allowsTheSignInSurface(String path) {
        assertThat(AuthHostAllowlist.allowed(path, "demo")).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/admin/master/console/",
        "/realms/demo/protocol/openid-connect/token/introspect",
        "/realms/demo/clients-registrations/default",
        "/realms/master/protocol/openid-connect/token",
        "/realms/demo/login-actions/..%2F..%2Fadmin",
        "/realms/demo/login-actions/../../admin",
        "/realms/demo/login-actions/./x",
        "//admin",
        "//admin/master/console",
        "/realms/demo/protocol/openid-connect/token%2Fintrospect",
        "/realms/demo/protocol/openid-connect/token%2fintrospect",
        "/realms/demo/login-actions/x;jsessionid=1",
        "/realms/demo\\admin",
        "/realms/demo/login-actions/",
        "/realms/demo/protocol/openid-connect/",
        "/realms/demo2/login-actions/x",
        "/resources/",
        "/",
        ""
    })
    void allowlistRefusesEncodedAndDotSegmentPaths(String path) {
        assertThat(AuthHostAllowlist.allowed(path, "demo")).isFalse();
    }

    private static final KnownRealms DEMO_AND_ACME = realm -> realm.equals("demo") || realm.equals("t-acme");

    @Test
    void knownTenantRealmAllowed() {
        assertThat(AuthHostAllowlist.allowed("/realms/t-acme/protocol/openid-connect/auth", DEMO_AND_ACME)).isTrue();
        assertThat(AuthHostAllowlist.allowed("/realms/t-acme/login-actions/authenticate", DEMO_AND_ACME)).isTrue();
        assertThat(AuthHostAllowlist.allowed("/realms/demo/.well-known/openid-configuration", DEMO_AND_ACME)).isTrue();
        assertThat(AuthHostAllowlist.allowed("/realms/t-acme/protocol/openid-connect/token/introspect",
                DEMO_AND_ACME)).isFalse();
    }

    @Test
    void unknownRealmRefused() {
        assertThat(AuthHostAllowlist.allowed("/realms/t-other/protocol/openid-connect/auth", DEMO_AND_ACME)).isFalse();
        assertThat(AuthHostAllowlist.allowed("/realms/master/protocol/openid-connect/token", DEMO_AND_ACME)).isFalse();
        assertThat(AuthHostAllowlist.allowed("/realms//protocol/openid-connect/auth", DEMO_AND_ACME)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/realms/t%2Facme/protocol/openid-connect/auth",
        "/realms/t%2facme/protocol/openid-connect/auth",
        "/realms/demo%2F..%2Ft-acme/protocol/openid-connect/auth",
        "/realms/../t-acme/protocol/openid-connect/auth"
    })
    void realmWithEncodedSlashRefused(String path) {
        assertThat(AuthHostAllowlist.allowed(path, DEMO_AND_ACME)).isFalse();
    }

    @Test
    void nullIsRefused() {
        assertThat(AuthHostAllowlist.allowed(null, "demo")).isFalse();
    }
}
