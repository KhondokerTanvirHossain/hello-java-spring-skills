package com.elioo.gateway.auth.keycloak;

import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import com.elioo.gateway.auth.AuthProperties;
import com.elioo.gateway.auth.AuthServerUnavailableException;

import reactor.core.publisher.Mono;

/**
 * The gateway's calls to Keycloak for web sessions (the sign-in's code exchange, the ID token's key set and
 * userinfo at the callback, and every session refresh) on a pool of their own, {@code elioo-auth-token},
 * within the token endpoint's budget. A call that gets
 * no answer (connect error, timeout, no pooled connection in time) or a 5xx is an
 * {@link AuthServerUnavailableException}, answered 503: it says nothing about the user, so it must never
 * read as a refused grant (401). A 4xx goes on to Spring's token response reader, which reads its
 * {@code error} ({@code invalid_grant}: the refresh token is spent or its session ended).
 */
public final class TokenEndpointClient {

    /** The pool's name, beside introspection's {@code elioo-auth-server}. */
    public static final String POOL = "elioo-auth-token";

    private final WebClient webClient;

    private TokenEndpointClient(WebClient webClient) {
        this.webClient = webClient;
    }

    public static TokenEndpointClient create(AuthProperties.TokenEndpoint budget) {
        return new TokenEndpointClient(WebClient.builder()
                .clientConnector(KeycloakAuthConfig.connector(POOL, budget))
                .filter(unavailableAsError())
                .build());
    }

    public WebClient webClient() {
        return webClient;
    }

    private static ExchangeFilterFunction unavailableAsError() {
        return (request, next) -> next.exchange(request)
                .onErrorMap(WebClientRequestException.class, error -> new AuthServerUnavailableException(
                        "token endpoint not reachable: " + error.getMostSpecificCause().getClass().getSimpleName(), error))
                .flatMap(response -> response.statusCode().is5xxServerError()
                        ? response.releaseBody().then(Mono.error(new AuthServerUnavailableException(
                                "token endpoint answered " + response.statusCode().value())))
                        : Mono.just(response));
    }
}
