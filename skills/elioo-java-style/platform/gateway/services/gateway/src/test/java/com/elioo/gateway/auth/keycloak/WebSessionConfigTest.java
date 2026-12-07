package com.elioo.gateway.auth.keycloak;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository;

/** The browser's cookies keep their attributes; only Secure follows the setting (off for local http). */
class WebSessionConfigTest {

    private final WebSessionConfig config = new WebSessionConfig();

    private static MockServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/"));
    }

    @Test
    void sessionCookie() {
        for (boolean secure : new boolean[] {true, false}) {
            MockServerWebExchange exchange = exchange();

            config.webSessionIdResolver(secure).setSessionId(exchange, "s1");

            ResponseCookie cookie = exchange.getResponse().getCookies().getFirst("SESSION");
            assertThat(cookie.getValue()).isEqualTo("s1");
            assertThat(cookie.isHttpOnly()).isTrue();
            assertThat(cookie.isSecure()).isEqualTo(secure);
            assertThat(cookie.getSameSite()).isEqualTo("Lax");
            assertThat(cookie.getPath()).isEqualTo("/");
            assertThat(cookie.getMaxAge().isNegative()).isTrue();
        }
    }

    @Test
    void csrfCookieIsReadable() {
        for (boolean secure : new boolean[] {true, false}) {
            MockServerWebExchange exchange = exchange();
            CookieServerCsrfTokenRepository repository = config.csrfTokenRepository(secure);

            repository.generateToken(exchange).flatMap(token -> repository.saveToken(exchange, token)).block();

            ResponseCookie cookie = exchange.getResponse().getCookies().getFirst("XSRF-TOKEN");
            assertThat(cookie.isHttpOnly()).isFalse();
            assertThat(cookie.isSecure()).isEqualTo(secure);
            assertThat(cookie.getSameSite()).isEqualTo("Lax");
            assertThat(cookie.getPath()).isEqualTo("/");
        }
    }
}
