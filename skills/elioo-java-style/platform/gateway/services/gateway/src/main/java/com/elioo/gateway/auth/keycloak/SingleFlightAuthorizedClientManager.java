package com.elioo.gateway.auth.keycloak;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.session.ReactiveSessionRepository;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebSession;

import com.elioo.gateway.auth.AuthServerUnavailableException;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * The session's tokens, refreshed single-flight per session across every replica (spec §5.4): refresh
 * tokens are single-use, so of all the requests riding one session only one may spend it.
 * <ol>
 *   <li>The request's own copy of the authorized client is used as it is while its access token has more
 *       than 60 s to live (the refresh provider's own clock skew). No client: empty (401).</li>
 *   <li>Otherwise the session's {@link RefreshLock}. <b>Holder:</b> the session is read again from Redis
 *       (a request that read it before another's refresh would spend a dead refresh token); a fresh token
 *       there is used, else the delegate refreshes, the session is saved to Redis, and only then is the
 *       lock released. <b>Waiter:</b> waits for the lock (at most 5 s), then reads the session again from
 *       Redis and takes its fresh token. When the wait runs out with the lock still held, one more try
 *       for it (F24), else 503.</li>
 *   <li>Refresh refused ({@code invalid_grant}): one more read of the session; a fresh token there (another
 *       replica refreshed) is used, else the session ends: empty (401). Any other failure (the token
 *       endpoint down, slow or 5xx; Redis): an error, answered 503, and the session is kept. A waiter that
 *       finds no fresh token: 503.</li>
 * </ol>
 * A client taken from Redis becomes the request's own (its session attribute), so the request's session,
 * written back when the response commits, never carries the older tokens over the newer ones. Every step
 * is a non-blocking call; nothing waits on a Netty thread.
 */
@Slf4j
public final class SingleFlightAuthorizedClientManager implements ReactiveOAuth2AuthorizedClientManager {

    /** The refresh provider's clock skew: a token with less than this to live is refreshed. */
    static final Duration CLOCK_SKEW = Duration.ofSeconds(60);
    /** The longest a request waits on another's refresh: the lock's own expiry. */
    static final Duration WAIT = Duration.ofSeconds(5);

    private final ReactiveOAuth2AuthorizedClientManager delegate;
    private final ServerOAuth2AuthorizedClientRepository clients;
    private final SessionReads sessions;
    private final RefreshLock lock;
    private final Clock clock;

    /**
     * {@code delegate}: refreshes (refresh-token provider, 60 s clock skew) and keeps the session as it is on
     * a failure; {@code clients}: the session-backed repository both read and write.
     */
    public SingleFlightAuthorizedClientManager(ReactiveOAuth2AuthorizedClientManager delegate,
            ServerOAuth2AuthorizedClientRepository clients, ReactiveSessionRepository<?> sessions, RefreshLock lock) {
        this(delegate, clients, sessions, lock, Clock.systemUTC());
    }

    SingleFlightAuthorizedClientManager(ReactiveOAuth2AuthorizedClientManager delegate,
            ServerOAuth2AuthorizedClientRepository clients, ReactiveSessionRepository<?> sessions, RefreshLock lock,
            Clock clock) {
        this.delegate = delegate;
        this.clients = clients;
        this.sessions = new SessionReads(sessions);
        this.lock = lock;
        this.clock = clock;
    }

    /** One refresh: the request, its exchange and session, and the client the request read. */
    private record Refresh(OAuth2AuthorizeRequest request, ServerWebExchange exchange, String sessionId,
            OAuth2AuthorizedClient read) {

        String registrationId() {
            return request.getClientRegistrationId();
        }
    }

    @Override
    public Mono<OAuth2AuthorizedClient> authorize(OAuth2AuthorizeRequest request) {
        ServerWebExchange exchange = request.getAttribute(ServerWebExchange.class.getName());
        if (exchange == null) {
            return Mono.error(new IllegalArgumentException("the request's ServerWebExchange attribute is required"));
        }
        return clients.<OAuth2AuthorizedClient>loadAuthorizedClient(request.getClientRegistrationId(),
                        request.getPrincipal(), exchange)
                .flatMap(read -> usable(read)
                        ? Mono.just(read)
                        : exchange.getSession().flatMap(session ->
                                refresh(new Refresh(request, exchange, session.getId(), read))));
    }

    private Mono<OAuth2AuthorizedClient> refresh(Refresh r) {
        return lock.tryAcquire(r.sessionId())
                .flatMap(owner -> owner.isPresent() ? asHolder(r, owner.get()) : asWaiter(r));
    }

    /**
     * The holder's work runs to its end even if this request is cancelled (the browser went away): a refresh
     * cut off after Keycloak spent the refresh token, but before the session saved the new one, would leave
     * the session with a dead refresh token. The lock is released however it ends.
     */
    private Mono<OAuth2AuthorizedClient> asHolder(Refresh r, String owner) {
        Mono<OAuth2AuthorizedClient> held = Mono.usingWhen(Mono.just(owner), taken -> refreshHeld(r),
                taken -> release(r, taken), (taken, error) -> release(r, taken), taken -> release(r, taken));
        return Mono.deferContextual(context -> Mono.fromFuture(held.contextWrite(context).toFuture(), true));
    }

    private Mono<Void> release(Refresh r, String owner) {
        return lock.release(r.sessionId(), owner).onErrorResume(error -> {
            log.warn("The session's refresh lock could not be released (it expires by itself): {}", error.toString());
            return Mono.empty();
        });
    }

    private Mono<OAuth2AuthorizedClient> refreshHeld(Refresh r) {
        return sessions.authorizedClient(r.sessionId(), r.registrationId()).flatMap(stored -> {
            if (stored.isEmpty()) {
                return end(r, "the session holds no tokens any more");
            }
            OAuth2AuthorizedClient latest = stored.get();
            return usable(latest) ? adopt(r, latest) : adopt(r, latest).then(refreshNow(r));
        });
    }

    /** The delegate refreshes into the request's session, which goes to Redis before the lock is released. */
    private Mono<OAuth2AuthorizedClient> refreshNow(Refresh r) {
        return delegate.authorize(r.request())
                .flatMap(refreshed -> r.exchange().getSession().flatMap(WebSession::save).thenReturn(refreshed))
                .onErrorResume(SingleFlightAuthorizedClientManager::refused, rejection -> afterRefusal(r));
    }

    private Mono<OAuth2AuthorizedClient> afterRefusal(Refresh r) {
        return sessions.authorizedClient(r.sessionId(), r.registrationId())
                .flatMap(stored -> stored.filter(this::usable)
                        .map(fresh -> adopt(r, fresh))
                        .orElseGet(() -> end(r, "the auth server refused the refresh token")));
    }

    private Mono<OAuth2AuthorizedClient> asWaiter(Refresh r) {
        return lock.awaitRelease(r.sessionId(), WAIT)
                .thenReturn(Boolean.TRUE)
                .onErrorResume(RefreshLock.StillHeldException.class, stillHeld -> Mono.just(Boolean.FALSE))
                .flatMap(released -> released ? afterWait(r) : lastTry(r));
    }

    private Mono<OAuth2AuthorizedClient> afterWait(Refresh r) {
        return sessions.authorizedClient(r.sessionId(), r.registrationId()).flatMap(stored -> {
            if (stored.isEmpty()) {
                return end(r, "the session ended during another request's refresh");
            }
            return usable(stored.get())
                    ? adopt(r, stored.get())
                    : Mono.error(new AuthServerUnavailableException("another request's refresh brought no fresh token"));
        });
    }

    /** F24: the wait ran out with the lock still held: one more try for it, else 503. */
    private Mono<OAuth2AuthorizedClient> lastTry(Refresh r) {
        return lock.tryAcquire(r.sessionId()).flatMap(owner -> owner.isPresent()
                ? asHolder(r, owner.get())
                : Mono.error(new AuthServerUnavailableException("the session's refresh lock is still held")));
    }

    /** The stored client becomes the request's own; written only when it differs from what the request read. */
    private Mono<OAuth2AuthorizedClient> adopt(Refresh r, OAuth2AuthorizedClient latest) {
        if (sameTokens(r.read(), latest)) {
            return Mono.just(latest);
        }
        return clients.saveAuthorizedClient(latest, r.request().getPrincipal(), r.exchange()).thenReturn(latest);
    }

    /** The session ends (Redis and the browser's cookie); the request has no token: 401. */
    private static Mono<OAuth2AuthorizedClient> end(Refresh r, String why) {
        log.warn("Session ended: {}", why);
        return r.exchange().getSession().flatMap(WebSession::invalidate).then(Mono.empty());
    }

    /** The complement of the refresh provider's own test, with the same skew. */
    private boolean usable(OAuth2AuthorizedClient client) {
        Instant expiresAt = client.getAccessToken().getExpiresAt();
        return expiresAt == null || !clock.instant().isAfter(expiresAt.minus(CLOCK_SKEW));
    }

    private static boolean sameTokens(OAuth2AuthorizedClient one, OAuth2AuthorizedClient other) {
        return one.getAccessToken().getTokenValue().equals(other.getAccessToken().getTokenValue())
                && Objects.equals(value(one.getRefreshToken()), value(other.getRefreshToken()));
    }

    private static String value(OAuth2RefreshToken token) {
        return token == null ? null : token.getTokenValue();
    }

    private static boolean refused(Throwable error) {
        return error instanceof OAuth2AuthorizationException refused
                && OAuth2ErrorCodes.INVALID_GRANT.equals(refused.getError().getErrorCode());
    }
}
