package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The session cookie with {@code FLAGS_COOKIE_SECURE} at its default, {@code true}: the base class
 * switches {@code Secure} off (an inlined test property) so the other tests can use plain HTTP; this class
 * puts it back with a dynamic property, which ranks higher (its own context).
 */
@DisplayName("Session cookie in production")
class SecureCookieIntegrationTest extends AbstractFlagsServerTest {

    @DynamicPropertySource
    static void secureCookie(DynamicPropertyRegistry registry) {
        registry.add("server.servlet.session.cookie.secure", () -> "true");
    }

    @Test
    @DisplayName("the session cookie is HttpOnly, Secure and SameSite=Strict")
    void sessionCookieIsHttpOnlySecureSameSiteStrict() {
        HttpResponse<String> login = ConsoleSession.anonymous(baseUrl()).get("/login");

        String cookie = login.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith("JSESSIONID=")).findFirst().orElseThrow();

        assertThat(cookie).contains("HttpOnly").contains("Secure").contains("SameSite=Strict");
    }
}
