package com.elioo.gateway.route;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    @Test
    void nullIsRefused() {
        assertThat(AuthHostAllowlist.allowed(null, "demo")).isFalse();
    }
}
