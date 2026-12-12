package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The session cookie with {@code FLAGS_COOKIE_SECURE} unset: what application.properties defaults to.
 * Its own {@code @SpringBootTest} replaces the base class's, which sets {@code FLAGS_COOKIE_SECURE=false}
 * for plain-HTTP tests, and adds no override but the loopback bind.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@DisplayName("Session cookie in production")
class SecureCookieIntegrationTest extends AbstractFlagsServerTest {

    @Test
    @DisplayName("the session cookie is HttpOnly, Secure and SameSite=Strict")
    void sessionCookieIsHttpOnlySecureSameSiteStrict() {
        HttpResponse<String> login = ConsoleSession.anonymous(baseUrl()).get("/login");

        String cookie = login.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith("JSESSIONID=")).findFirst().orElseThrow();

        assertThat(cookie).contains("HttpOnly").contains("Secure").contains("SameSite=Strict");
    }
}
