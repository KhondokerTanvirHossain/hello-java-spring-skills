package com.elioo.gateway.auth.keycloak;

import java.util.Optional;
import java.util.function.Function;

import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebSession;

import com.elioo.gateway.auth.TokenSource;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * The web path's token (spec §5.3, §5.4): the access token of the session's authorized client, through
 * the authorized-client manager, which refreshes an expired one first. The client's own
 * {@code Authorization} header plays no part. A session signed in through anything but
 * {@code oauth2Login}, or none at all, has no token; so has one whose refresh token Keycloak refused, and one whose
 * registration is gone (its tenant was removed, R23): neither its token nor a refresh of it is used.
 * Any other failure (Redis, the token endpoint) is an error, which the check answers 503.
 */
@Slf4j
public final class SessionTokenSource implements TokenSource {

    private final ReactiveOAuth2AuthorizedClientManager manager;
    private final Function<String, Mono<Boolean>> registered;

    /** Every session's registration counts as present (tests of the token path alone). */
    public SessionTokenSource(ReactiveOAuth2AuthorizedClientManager manager) {
        this.manager = manager;
        this.registered = id -> Mono.just(Boolean.TRUE);
    }

    /**
     * {@code manager}: the refreshing manager, {@link SingleFlightAuthorizedClientManager} (which ends a session
     * whose refresh Keycloak refused, after one re-read); an {@code invalid_grant} reaching here is 401 too.
     * {@code registrations}: a session whose registration they no longer hold has no token.
     */
    public SessionTokenSource(ReactiveOAuth2AuthorizedClientManager manager,
            ReactiveClientRegistrationRepository registrations) {
        this.manager = manager;
        this.registered = id -> registrations.findByRegistrationId(id).hasElement();
    }

    @Override
    public Mono<Optional<String>> token(ServerWebExchange exchange) {
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(SecurityContext::getAuthentication)
                .filter(OAuth2AuthenticationToken.class::isInstance)
                .cast(OAuth2AuthenticationToken.class)
                .filterWhen(signedIn -> registered.apply(signedIn.getAuthorizedClientRegistrationId()))
                .flatMap(signedIn -> manager.authorize(OAuth2AuthorizeRequest
                        .withClientRegistrationId(signedIn.getAuthorizedClientRegistrationId())
                        .principal(signedIn)
                        .attribute(ServerWebExchange.class.getName(), exchange)
                        .build()))
                .map(client -> Optional.of(client.getAccessToken().getTokenValue()))
                .onErrorResume(SessionTokenSource::refreshRefused, refused -> {
                    log.warn("Session refresh refused by the auth server: {}", OAuth2ErrorCodes.INVALID_GRANT);
                    return Mono.just(Optional.empty());
                })
                .defaultIfEmpty(Optional.empty());
    }

    /** The auth server called the session's token inactive: the session ends with it. */
    @Override
    public Mono<Void> rejected(ServerWebExchange exchange) {
        return exchange.getSession().flatMap(WebSession::invalidate);
    }

    private static boolean refreshRefused(Throwable error) {
        return error instanceof OAuth2AuthorizationException refused
                && OAuth2ErrorCodes.INVALID_GRANT.equals(refused.getError().getErrorCode());
    }
}
