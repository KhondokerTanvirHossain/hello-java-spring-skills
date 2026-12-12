package com.elioo.gateway.auth.keycloak;

import java.util.Map;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;

import com.elioo.gateway.auth.TokenCheck;
import com.elioo.gateway.auth.TokenClaims;
import com.elioo.gateway.auth.TokenVerdict;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * RFC 7662 token introspection against Keycloak, with the gateway's client credentials (HTTP Basic).
 * No cache: every check is one call. A 200 with {@code active: true} and a {@code sub} is active, a 200
 * with {@code active: false} is inactive, and every other answer (4xx, 5xx, timeout, connection error,
 * a 200 that is not the expected JSON) is unavailable and logged at ERROR, without the body or the token.
 * A 4xx is {@code Unavailable("refused")}: Keycloak is up but refuses the gateway (its client or the realm is
 * missing, disabled or has the wrong secret), which the {@code auth-server} breaker does not count.
 */
@Slf4j
public final class Rfc7662TokenCheck implements TokenCheck {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private static final String UNAVAILABLE_LOG = "Token introspection unavailable: {}";

    private final WebClient client;
    private final KeycloakEndpoints endpoints;
    private final String clientId;
    private final String clientSecret;
    private final LocalJwtPreCheck preCheck;
    private final boolean readTenantClaims;

    public Rfc7662TokenCheck(WebClient introspectionClient, KeycloakEndpoints endpoints, String clientId,
            String clientSecret, LocalJwtPreCheck preCheck) {
        this(introspectionClient, endpoints, clientId, clientSecret, preCheck, false);
    }

    /** With {@code readTenantClaims}, an active verdict carries the answer's tenant claims. */
    public Rfc7662TokenCheck(WebClient introspectionClient, KeycloakEndpoints endpoints, String clientId,
            String clientSecret, LocalJwtPreCheck preCheck, boolean readTenantClaims) {
        this.readTenantClaims = readTenantClaims;
        this.client = introspectionClient;
        this.endpoints = endpoints;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.preCheck = preCheck;
    }

    @Override
    public Mono<TokenVerdict> check(String token) {
        return preCheck.check(token).flatMap(local -> local.isPresent()
                ? Mono.just(local.get()) : introspect(token));
    }

    private Mono<TokenVerdict> introspect(String token) {
        return client.post()
                .uri(endpoints.introspection())
                .headers(h -> h.setBasicAuth(clientId, clientSecret))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData("token", token).with("token_type_hint", "access_token"))
                .exchangeToMono(response -> {
                    if (response.statusCode().value() != 200) {
                        String statusClass = response.statusCode().value() / 100 + "xx";
                        TokenVerdict verdict = response.statusCode().is4xxClientError()
                                ? refused("status " + statusClass) : unavailable("status " + statusClass);
                        return response.releaseBody().then(Mono.just(verdict));
                    }
                    return response.bodyToMono(MAP).map(this::verdictOf)
                            .switchIfEmpty(Mono.fromSupplier(() -> unavailable("empty body")));
                })
                .onErrorResume(e -> Mono.just(unavailable(e.getClass().getSimpleName())));
    }

    private TokenVerdict verdictOf(Map<String, Object> body) {
        Object active = body.get("active");
        if (Boolean.FALSE.equals(active)) {
            return new TokenVerdict.Inactive("inactive");
        }
        if (Boolean.TRUE.equals(active)) {
            return body.get("sub") instanceof String sub && !sub.isBlank()
                    ? new TokenVerdict.Active(sub, readTenantClaims
                            ? TokenClaims.fromIntrospection(body) : TokenClaims.NONE) : new TokenVerdict.Inactive("no-subject");
        }
        return unavailable("no active flag");
    }

    private static TokenVerdict unavailable(String reason) {
        log.error(UNAVAILABLE_LOG, reason);
        return new TokenVerdict.Unavailable("introspection");
    }

    private static TokenVerdict refused(String reason) {
        log.error(UNAVAILABLE_LOG, reason + ", the gateway's client or the realm is refused");
        return new TokenVerdict.Unavailable(TokenVerdict.Unavailable.REFUSED);
    }
}
