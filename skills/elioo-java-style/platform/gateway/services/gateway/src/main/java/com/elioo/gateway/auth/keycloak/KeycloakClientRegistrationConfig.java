package com.elioo.gateway.auth.keycloak;

import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.server.DefaultServerOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.server.ServerAuthorizationRequestRepository;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.server.WebSessionOAuth2ServerAuthorizationRequestRepository;
import org.springframework.security.oauth2.client.web.server.WebSessionServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.oidc.IdTokenClaimNames;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/**
 * Web sign-in on a Keycloak system (P49, spec §5.4): the client registration {@code keycloak}, the
 * gateway's confidential client with PKCE, built in code so that startup makes no discovery call. The
 * browser goes to the public issuer; the gateway's own calls (code exchange, key set, userinfo) go to
 * the internal URL. The tokens live in the session (Redis), never in the gateway's memory.
 */
@Configuration
@ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "keycloak", matchIfMissing = true)
public class KeycloakClientRegistrationConfig {

    /** The registration id, and so the paths {@code /oauth2/authorization/keycloak} and {@code /login/oauth2/code/keycloak}. */
    public static final String REGISTRATION_ID = "keycloak";

    @Bean
    public ReactiveClientRegistrationRepository clientRegistrations(KeycloakProperties properties,
            KeycloakEndpoints kc) {
        ClientRegistration keycloak = ClientRegistration.withRegistrationId(REGISTRATION_ID)
                .clientName(REGISTRATION_ID)
                .clientId(properties.clientId())
                .clientSecret(properties.clientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(trim(properties.publicBaseUrl().toString()) + "/login/oauth2/code/" + REGISTRATION_ID)
                .scope(OidcScopes.OPENID)
                .authorizationUri(kc.authorization().toString())
                .tokenUri(kc.token().toString())
                .jwkSetUri(kc.jwks().toString())
                .userInfoUri(kc.userInfo().toString())
                .userNameAttributeName(IdTokenClaimNames.SUB)
                .issuerUri(kc.publicIssuer().toString())
                .providerConfigurationMetadata(Map.of("end_session_endpoint", kc.endSession().toString()))
                .build();
        return new InMemoryReactiveClientRegistrationRepository(keycloak);
    }

    /** The authorized client (access, refresh and ID token) is a session attribute, so it lives in Redis. */
    @Bean
    public ServerOAuth2AuthorizedClientRepository authorizedClients() {
        return new WebSessionServerOAuth2AuthorizedClientRepository();
    }

    /** The authorization request carries a PKCE challenge (S256), though the client is confidential. */
    @Bean
    public ServerOAuth2AuthorizationRequestResolver authorizationRequestResolver(
            ReactiveClientRegistrationRepository clientRegistrations) {
        DefaultServerOAuth2AuthorizationRequestResolver resolver =
                new DefaultServerOAuth2AuthorizationRequestResolver(clientRegistrations);
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        return resolver;
    }

    /**
     * The pending sign-in (state, nonce, PKCE verifier) is kept in the session, and the session is written
     * at once: left to the response's commit, a Redis failure would surface after every error handler, as a
     * bare 500 instead of the 503 envelope ({@code GatewayErrorHandler}).
     */
    @Bean
    public ServerAuthorizationRequestRepository<OAuth2AuthorizationRequest> authorizationRequests() {
        WebSessionOAuth2ServerAuthorizationRequestRepository session = new WebSessionOAuth2ServerAuthorizationRequestRepository();
        return new ServerAuthorizationRequestRepository<>() {
            @Override
            public Mono<OAuth2AuthorizationRequest> loadAuthorizationRequest(ServerWebExchange exchange) {
                return session.loadAuthorizationRequest(exchange);
            }

            @Override
            public Mono<Void> saveAuthorizationRequest(OAuth2AuthorizationRequest request, ServerWebExchange exchange) {
                // A failed write leaves the new session empty, so the commit does not try again.
                return session.saveAuthorizationRequest(request, exchange)
                        .then(exchange.getSession().flatMap(web -> web.save()
                                .doOnError(error -> web.getAttributes().clear())));
            }

            @Override
            public Mono<OAuth2AuthorizationRequest> removeAuthorizationRequest(ServerWebExchange exchange) {
                return session.removeAuthorizationRequest(exchange);
            }
        };
    }

    /**
     * The session's token, refreshed when it is expired or about to be (60 s skew). The one seam for
     * refresh: single-flight across replicas replaces this bean.
     */
    @Bean
    public ReactiveOAuth2AuthorizedClientManager sessionAuthorizedClientManager(
            ReactiveClientRegistrationRepository clientRegistrations, ServerOAuth2AuthorizedClientRepository authorizedClients) {
        DefaultReactiveOAuth2AuthorizedClientManager manager =
                new DefaultReactiveOAuth2AuthorizedClientManager(clientRegistrations, authorizedClients);
        // Refresh only: a session without an authorized client has no token (401), it never starts a sign-in.
        manager.setAuthorizedClientProvider(ReactiveOAuth2AuthorizedClientProviderBuilder.builder().refreshToken().build());
        return manager;
    }

    @Bean
    public SessionTokenSource sessionTokenSource(ReactiveOAuth2AuthorizedClientManager sessionAuthorizedClientManager) {
        return new SessionTokenSource(sessionAuthorizedClientManager);
    }

    private static String trim(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
