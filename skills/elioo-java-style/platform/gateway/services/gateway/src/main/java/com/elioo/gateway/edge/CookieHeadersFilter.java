package com.elioo.gateway.edge;

import java.util.ArrayList;
import java.util.Optional;

import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;

/**
 * Cookies belong to the gateway on the app host: a request's {@code Cookie} never reaches a service
 * and a service's {@code Set-Cookie} never reaches the browser. On the auth host it does nothing,
 * since Keycloak's own cookies must pass both ways. One instance per direction.
 */
public final class CookieHeadersFilter implements HttpHeadersFilter, Ordered {

    private final Type type;
    private final Optional<KeycloakEndpoints> keycloak;

    CookieHeadersFilter(Type type, Optional<KeycloakEndpoints> keycloak) {
        this.type = type;
        this.keycloak = keycloak;
    }

    @Override
    public boolean supports(Type candidate) {
        return candidate == type;
    }

    @Override
    public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
        if (Hosts.isAuthHost(exchange.getRequest(), keycloak)) {
            return input;
        }
        HttpHeaders out = new HttpHeaders();
        input.forEach((name, values) -> {
            if (!name.equalsIgnoreCase(type == Type.REQUEST ? HttpHeaders.COOKIE : HttpHeaders.SET_COOKIE)) {
                out.put(name, new ArrayList<>(values));
            }
        });
        return out;
    }

    @Override
    public int getOrder() {
        return 1001;
    }

    /** The two beans: Spring Cloud Gateway asks each filter for one direction only. */
    @Configuration
    static class Beans {

        @Bean
        CookieHeadersFilter requestCookieHeadersFilter(Optional<KeycloakEndpoints> keycloak) {
            return new CookieHeadersFilter(Type.REQUEST, keycloak);
        }

        @Bean
        CookieHeadersFilter responseCookieHeadersFilter(Optional<KeycloakEndpoints> keycloak) {
            return new CookieHeadersFilter(Type.RESPONSE, keycloak);
        }
    }
}
