package com.elioo.gateway.auth.keycloak;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.ReactiveOAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveRefreshTokenTokenResponseClient;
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
import org.springframework.session.ReactiveSessionRepository;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.auth.AuthProperties;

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

    /** A session's refresh lock expires by itself after this, so a replica that dies holding it stops no one longer. */
    static final Duration REFRESH_LOCK_EXPIRY = Duration.ofSeconds(5);

    private static final String TENANCY = "elioo.tenancy.enabled";

    /** Tenancy off: the one registration, {@code keycloak}. Tenancy on, {@code TenancyConfig} has the tenant-aware one. */
    @Bean
    @ConditionalOnProperty(name = TENANCY, havingValue = "false", matchIfMissing = true)
    public ReactiveClientRegistrationRepository clientRegistrations(KeycloakProperties properties,
            KeycloakEndpoints kc) {
        return new InMemoryReactiveClientRegistrationRepository(registration(REGISTRATION_ID, properties, kc,
                sharedRedirectUri(properties), Set.of(OidcScopes.OPENID)));
    }

    /**
     * One of the gateway's registrations: its confidential client, in the realm {@code kc} names, built in code so
     * that startup makes no discovery call. {@code scopes} keep their order in the authorization request.
     */
    public static ClientRegistration registration(String id, KeycloakProperties p, KeycloakEndpoints kc,
            String redirectUri, Set<String> scopes) {
        return ClientRegistration.withRegistrationId(id)
                .clientName(id)
                .clientId(p.clientId())
                .clientSecret(p.clientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(redirectUri)
                .scope(scopes)
                .authorizationUri(kc.authorization().toString())
                .tokenUri(kc.token().toString())
                .jwkSetUri(kc.jwks().toString())
                .userInfoUri(kc.userInfo().toString())
                .userNameAttributeName(IdTokenClaimNames.SUB)
                .issuerUri(kc.publicIssuer().toString())
                .providerConfigurationMetadata(Map.of("end_session_endpoint", kc.endSession().toString()))
                .build();
    }

    /** The {@code keycloak} registration's redirect URI: the gateway's public base URL. */
    public static String sharedRedirectUri(KeycloakProperties p) {
        return trim(p.publicBaseUrl().toString()) + "/login/oauth2/code/" + REGISTRATION_ID;
    }

    /** The authorized client (access, refresh and ID token) is a session attribute, so it lives in Redis. */
    @Bean
    public ServerOAuth2AuthorizedClientRepository authorizedClients() {
        return new WebSessionServerOAuth2AuthorizedClientRepository();
    }

    /** The authorization request carries a PKCE challenge (S256), though the client is confidential. */
    @Bean
    @ConditionalOnProperty(name = TENANCY, havingValue = "false", matchIfMissing = true)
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

    /** The token endpoint's calls (code exchange, refresh) on their own pool and budget; failures are 503. */
    @Bean
    public TokenEndpointClient tokenEndpointClient(AuthProperties properties) {
        return TokenEndpointClient.create(properties.tokenEndpoint());
    }

    /** The sign-in's code exchange (oauth2Login takes this bean), within the token endpoint's budget. */
    @Bean
    public ReactiveOAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> authorizationCodeTokenResponseClient(
            TokenEndpointClient tokenEndpoint) {
        WebClientReactiveAuthorizationCodeTokenResponseClient client = new WebClientReactiveAuthorizationCodeTokenResponseClient();
        client.setWebClient(tokenEndpoint.webClient());
        return client;
    }

    /** A session's refresh, within the token endpoint's budget. */
    @Bean
    public ReactiveOAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest> refreshTokenResponseClient(
            TokenEndpointClient tokenEndpoint) {
        WebClientReactiveRefreshTokenTokenResponseClient client = new WebClientReactiveRefreshTokenTokenResponseClient();
        client.setWebClient(tokenEndpoint.webClient());
        return client;
    }

    /**
     * The session's token, refreshed when it expires in 60 s or less, single-flight per session across every
     * replica (a Redis lock of 5 s beside the sessions). The one seam for refresh, used by SessionTokenSource.
     */
    @Bean
    public ReactiveOAuth2AuthorizedClientManager sessionAuthorizedClientManager(
            ReactiveClientRegistrationRepository clientRegistrations, ServerOAuth2AuthorizedClientRepository authorizedClients,
            ReactiveOAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest> refreshTokenResponseClient,
            ReactiveSessionRepository<?> sessions, ReactiveStringRedisTemplate redis) {
        DefaultReactiveOAuth2AuthorizedClientManager refreshing =
                new DefaultReactiveOAuth2AuthorizedClientManager(clientRegistrations, authorizedClients);
        // Refresh only: a session without an authorized client has no token (401), it never starts a sign-in.
        refreshing.setAuthorizedClientProvider(ReactiveOAuth2AuthorizedClientProviderBuilder.builder()
                .refreshToken(refresh -> refresh.accessTokenResponseClient(refreshTokenResponseClient)
                        .clockSkew(SingleFlightAuthorizedClientManager.CLOCK_SKEW))
                .build());
        // A failed refresh leaves the session as it is: the single-flight manager decides (re-read, end, or 503).
        refreshing.setAuthorizationFailureHandler((failure, principal, attributes) -> Mono.empty());
        return new SingleFlightAuthorizedClientManager(refreshing, authorizedClients, sessions,
                new RefreshLock(redis, REFRESH_LOCK_EXPIRY));
    }

    @Bean
    public SessionTokenSource sessionTokenSource(ReactiveOAuth2AuthorizedClientManager sessionAuthorizedClientManager,
            ReactiveClientRegistrationRepository clientRegistrations) {
        return new SessionTokenSource(sessionAuthorizedClientManager, clientRegistrations);
    }

    private static String trim(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
