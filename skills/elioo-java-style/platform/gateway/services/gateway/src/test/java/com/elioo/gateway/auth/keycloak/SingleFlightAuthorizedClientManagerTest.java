package com.elioo.gateway.auth.keycloak;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.session.MapSession;
import org.springframework.session.ReactiveMapSessionRepository;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebSession;

import com.elioo.gateway.auth.AuthServerUnavailableException;

import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * The single-flight algorithm with its collaborators stubbed: which branch takes the lock, when the
 * session is read again, saved, ended or kept, and that the lock is always released by its holder.
 * Across replicas and against a real Redis: RefreshIntegrationTest and RefreshLockIntegrationTest.
 */
class SingleFlightAuthorizedClientManagerTest {

    private static final String SESSION = "s1";
    private static final ClientRegistration KEYCLOAK = ClientRegistration.withRegistrationId("keycloak")
            .clientId("demo-gateway").authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("https://app.example/login/oauth2/code/keycloak")
            .authorizationUri("https://auth.example/auth").tokenUri("http://kc/token").build();

    private final ReactiveOAuth2AuthorizedClientManager delegate = mock(ReactiveOAuth2AuthorizedClientManager.class);
    private final ServerOAuth2AuthorizedClientRepository clients = mock(ServerOAuth2AuthorizedClientRepository.class);
    private final ReactiveMapSessionRepository stored = new ReactiveMapSessionRepository(new ConcurrentHashMap<>());
    private final RefreshLock lock = mock(RefreshLock.class);
    private final WebSession webSession = mock(WebSession.class);
    private final SingleFlightAuthorizedClientManager manager =
            new SingleFlightAuthorizedClientManager(delegate, clients, stored, lock);

    private final OAuth2AuthenticationToken principal = new OAuth2AuthenticationToken(
            new DefaultOAuth2User(List.of(), Map.of("sub", "u1"), "sub"), List.of(), "keycloak");
    private MockServerWebExchange exchange;
    private OAuth2AuthorizeRequest request;

    @BeforeEach
    void setUp() {
        exchange = MockServerWebExchange.builder(MockServerHttpRequest.get("/api/v2/appointment/patient/x"))
                .session(webSession).build();
        request = OAuth2AuthorizeRequest.withClientRegistrationId("keycloak").principal(principal)
                .attribute(ServerWebExchange.class.getName(), exchange).build();
        when(webSession.getId()).thenReturn(SESSION);
        when(webSession.save()).thenReturn(Mono.empty());
        when(webSession.invalidate()).thenReturn(Mono.empty());
        when(clients.saveAuthorizedClient(any(), any(), any())).thenReturn(Mono.empty());
        when(lock.release(anyString(), anyString())).thenReturn(Mono.empty());
    }

    private static OAuth2AuthorizedClient client(String access, String refresh, Duration lifeLeft) {
        Instant now = Instant.now();
        return new OAuth2AuthorizedClient(KEYCLOAK, "u1", new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                access, now.minusSeconds(240), now.plus(lifeLeft)), new OAuth2RefreshToken(refresh, now.minusSeconds(240)));
    }

    private void requestRead(OAuth2AuthorizedClient read) {
        when(clients.<OAuth2AuthorizedClient>loadAuthorizedClient(eq("keycloak"), any(), any())).thenReturn(Mono.just(read));
    }

    private void inRedis(OAuth2AuthorizedClient client) {
        MapSession session = new MapSession(SESSION);
        session.setAttribute(SessionReads.AUTHORIZED_CLIENTS, Map.of("keycloak", client));
        stored.save(session).block();
    }

    private static ClientAuthorizationException invalidGrant() {
        return new ClientAuthorizationException(new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT), "keycloak");
    }

    @Test
    void tokenWithMoreThanAMinuteLeftIsUsedWithoutTheLock() {
        OAuth2AuthorizedClient read = client("a1", "r1", Duration.ofSeconds(61));
        requestRead(read);

        StepVerifier.create(manager.authorize(request)).expectNext(read).verifyComplete();

        verifyNoInteractions(lock, delegate);
    }

    @Test
    void noAuthorizedClientIsEmpty() {
        when(clients.<OAuth2AuthorizedClient>loadAuthorizedClient(eq("keycloak"), any(), any())).thenReturn(Mono.empty());

        StepVerifier.create(manager.authorize(request)).verifyComplete();

        verifyNoInteractions(lock, delegate);
    }

    @Test
    void holderRefreshesSavesTheSessionThenReleases() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        OAuth2AuthorizedClient refreshed = client("a2", "r2", Duration.ofMinutes(5));
        requestRead(stale);
        inRedis(stale);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.of("me")));
        when(delegate.authorize(request)).thenReturn(Mono.just(refreshed));

        StepVerifier.create(manager.authorize(request)).expectNext(refreshed).verifyComplete();

        InOrder order = inOrder(delegate, webSession, lock);
        order.verify(delegate).authorize(request);
        order.verify(webSession).save();
        order.verify(lock).release(SESSION, "me");
        verify(clients, never()).saveAuthorizedClient(any(), any(), any());
    }

    @Test
    void holderFindingAFreshTokenInRedisDoesNotRefresh() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        OAuth2AuthorizedClient fresh = client("a2", "r2", Duration.ofMinutes(5));
        requestRead(stale);
        inRedis(fresh);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.of("me")));

        StepVerifier.create(manager.authorize(request)).expectNext(fresh).verifyComplete();

        verifyNoInteractions(delegate);
        verify(clients).saveAuthorizedClient(fresh, principal, exchange);
        verify(lock).release(SESSION, "me");
    }

    @Test
    void refusedRefreshWithNothingFreshEndsTheSession() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        requestRead(stale);
        inRedis(stale);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.of("me")));
        when(delegate.authorize(request)).thenReturn(Mono.error(invalidGrant()));

        StepVerifier.create(manager.authorize(request)).verifyComplete();

        verify(webSession).invalidate();
        verify(lock).release(SESSION, "me");
    }

    @Test
    void anyOtherRefreshFailureIsAnErrorAndTheSessionIsKept() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        requestRead(stale);
        inRedis(stale);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.of("me")));
        when(delegate.authorize(request)).thenReturn(Mono.error(new AuthServerUnavailableException("down")));

        StepVerifier.create(manager.authorize(request)).verifyError(AuthServerUnavailableException.class);

        verify(webSession, never()).invalidate();
        verify(webSession, never()).save();
        verify(lock).release(SESSION, "me");
    }

    @Test
    void aLockThatCannotBeReleasedIsNotTheRequestsFailure() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        OAuth2AuthorizedClient refreshed = client("a2", "r2", Duration.ofMinutes(5));
        requestRead(stale);
        inRedis(stale);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.of("me")));
        when(delegate.authorize(request)).thenReturn(Mono.just(refreshed));
        when(lock.release(SESSION, "me")).thenReturn(Mono.error(new IllegalStateException("redis gone")));

        StepVerifier.create(manager.authorize(request)).expectNext(refreshed).verifyComplete();
    }

    /** The browser goes away mid-refresh: the refresh still lands in the session, and the lock is released. */
    @Test
    void aCancelledRequestStillFinishesItsRefresh() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        OAuth2AuthorizedClient refreshed = client("a2", "r2", Duration.ofMinutes(5));
        requestRead(stale);
        inRedis(stale);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.of("me")));
        when(delegate.authorize(request)).thenReturn(Mono.delay(Duration.ofMillis(200)).thenReturn(refreshed));

        Disposable subscription = manager.authorize(request).subscribe();
        subscription.dispose();

        verify(webSession, timeout(2000)).save();
        verify(lock, timeout(2000)).release(SESSION, "me");
    }

    @Test
    void waiterTakesTheTokenAnotherRequestSaved() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        OAuth2AuthorizedClient fresh = client("a2", "r2", Duration.ofMinutes(5));
        requestRead(stale);
        inRedis(fresh);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.empty()));
        when(lock.awaitRelease(SESSION, SingleFlightAuthorizedClientManager.WAIT)).thenReturn(Mono.empty());

        StepVerifier.create(manager.authorize(request)).expectNext(fresh).verifyComplete();

        verifyNoInteractions(delegate);
        verify(clients).saveAuthorizedClient(fresh, principal, exchange);
        verify(lock, never()).release(anyString(), anyString());
    }

    @Test
    void waiterFindingNoFreshTokenIsUnavailableAndKeepsTheSession() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        requestRead(stale);
        inRedis(stale);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.empty()));
        when(lock.awaitRelease(SESSION, SingleFlightAuthorizedClientManager.WAIT)).thenReturn(Mono.empty());

        StepVerifier.create(manager.authorize(request)).verifyError(AuthServerUnavailableException.class);

        verifyNoInteractions(delegate);
        verify(webSession, never()).invalidate();
    }

    @Test
    void waiterWhoseSessionEndedMeanwhileEndsItsOwnCopy() {
        requestRead(client("a1", "r1", Duration.ofSeconds(30)));
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.empty()));
        when(lock.awaitRelease(SESSION, SingleFlightAuthorizedClientManager.WAIT)).thenReturn(Mono.empty());

        StepVerifier.create(manager.authorize(request)).verifyComplete();

        verify(webSession).invalidate();
    }

    /** F24: the wait ran out with the lock still held; one more try takes it, and this request refreshes. */
    @Test
    void waitRunOutThenTheLockIsTakenAndTheRequestRefreshes() {
        OAuth2AuthorizedClient stale = client("a1", "r1", Duration.ofSeconds(30));
        OAuth2AuthorizedClient refreshed = client("a2", "r2", Duration.ofMinutes(5));
        requestRead(stale);
        inRedis(stale);
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.empty()), Mono.just(Optional.of("me")));
        when(lock.awaitRelease(SESSION, SingleFlightAuthorizedClientManager.WAIT))
                .thenReturn(Mono.error(new RefreshLock.StillHeldException()));
        when(delegate.authorize(request)).thenReturn(Mono.just(refreshed));

        StepVerifier.create(manager.authorize(request)).expectNext(refreshed).verifyComplete();

        verify(lock).release(SESSION, "me");
    }

    @Test
    void waitRunOutAndTheLockStillHeldIsUnavailable() {
        requestRead(client("a1", "r1", Duration.ofSeconds(30)));
        when(lock.tryAcquire(SESSION)).thenReturn(Mono.just(Optional.empty()));
        when(lock.awaitRelease(SESSION, SingleFlightAuthorizedClientManager.WAIT))
                .thenReturn(Mono.error(new RefreshLock.StillHeldException()));

        StepVerifier.create(manager.authorize(request)).verifyError(AuthServerUnavailableException.class);

        verifyNoInteractions(delegate);
        verify(lock, never()).release(anyString(), anyString());
    }
}
