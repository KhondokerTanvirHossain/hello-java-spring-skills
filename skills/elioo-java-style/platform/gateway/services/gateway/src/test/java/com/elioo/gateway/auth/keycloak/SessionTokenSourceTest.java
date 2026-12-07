package com.elioo.gateway.auth.keycloak;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** The session's token comes only from an oauth2Login session, through the (refreshing) manager. */
class SessionTokenSourceTest {

    private final ReactiveOAuth2AuthorizedClientManager manager = mock(ReactiveOAuth2AuthorizedClientManager.class);
    private final SessionTokenSource source = new SessionTokenSource(manager);
    private final MockServerWebExchange exchange =
            MockServerWebExchange.from(MockServerHttpRequest.get("/api/v2/appointment/patient/x"));

    private static final ClientRegistration KEYCLOAK = ClientRegistration.withRegistrationId("keycloak")
            .clientId("demo-gateway").authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("https://app.example/login/oauth2/code/keycloak")
            .authorizationUri("https://auth.example/auth").tokenUri("http://kc/token").build();

    private static OAuth2AuthenticationToken signedIn() {
        DefaultOAuth2User user = new DefaultOAuth2User(List.of(), Map.of("sub", "u1"), "sub");
        return new OAuth2AuthenticationToken(user, List.of(), "keycloak");
    }

    private Mono<Optional<String>> tokenAs(Authentication authentication) {
        return source.token(exchange).contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }

    @Test
    void signedInSessionGivesTheAuthorizedClientsAccessToken() {
        OAuth2AccessToken access = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "access-1",
                Instant.now(), Instant.now().plusSeconds(300));
        when(manager.authorize(any())).thenReturn(Mono.just(new OAuth2AuthorizedClient(KEYCLOAK, "u1", access)));

        StepVerifier.create(tokenAs(signedIn())).expectNext(Optional.of("access-1")).verifyComplete();

        ArgumentCaptor<OAuth2AuthorizeRequest> request = ArgumentCaptor.forClass(OAuth2AuthorizeRequest.class);
        verify(manager).authorize(request.capture());
        assertThat(request.getValue().getClientRegistrationId()).isEqualTo("keycloak");
        assertThat((ServerWebExchange) request.getValue().getAttribute(ServerWebExchange.class.getName()))
                .isSameAs(exchange);
    }

    @Test
    void noSignInOrAnotherKindOfAuthenticationHasNoToken() {
        StepVerifier.create(source.token(exchange)).expectNext(Optional.empty()).verifyComplete();
        StepVerifier.create(tokenAs(new TestingAuthenticationToken("u1", "pw")))
                .expectNext(Optional.empty()).verifyComplete();

        verify(manager, never()).authorize(any());
    }

    @Test
    void noAuthorizedClientHasNoToken() {
        when(manager.authorize(any())).thenReturn(Mono.empty());

        StepVerifier.create(tokenAs(signedIn())).expectNext(Optional.empty()).verifyComplete();
    }

    @Test
    void aRefusedRefreshHasNoToken() {
        when(manager.authorize(any())).thenReturn(Mono.error(new ClientAuthorizationException(
                new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT), "keycloak")));

        StepVerifier.create(tokenAs(signedIn())).expectNext(Optional.empty()).verifyComplete();
    }

    @Test
    void anyOtherFailureIsAnError() {
        when(manager.authorize(any())).thenReturn(Mono.error(new ClientAuthorizationException(
                new OAuth2Error(OAuth2ErrorCodes.SERVER_ERROR), "keycloak")));

        StepVerifier.create(tokenAs(signedIn())).verifyError(ClientAuthorizationException.class);
    }

    @Test
    void rejectedEndsTheSession() {
        StepVerifier.create(exchange.getSession().doOnNext(session -> session.getAttributes().put("a", "b"))
                        .then(source.rejected(exchange)).then(exchange.getSession()))
                .assertNext(session -> assertThat(session.isExpired()).isTrue())
                .verifyComplete();
    }
}
