package com.elioo.gateway.auth.firebase;

import java.time.Duration;
import java.util.Set;

import com.elioo.gateway.auth.TokenCheck;
import com.elioo.gateway.auth.TokenVerdict;
import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.FirebaseAuthException;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

/**
 * Firebase token check. The Firebase SDK blocks, so every verification runs on a bounded scheduler of its
 * own and is cut at {@code timeout}. A revoked, expired or invalid token, or a disabled user, is inactive.
 * Every other answer (certificates not fetched, a timeout, a full queue, anything unexpected) is unavailable
 * and logged at ERROR, never active and never thrown. No cache: the SDK's own certificate cache is the only one.
 */
@Slf4j
public final class FirebaseTokenCheck implements TokenCheck {

    private static final Set<AuthErrorCode> INACTIVE = Set.of(AuthErrorCode.REVOKED_ID_TOKEN,
            AuthErrorCode.EXPIRED_ID_TOKEN, AuthErrorCode.INVALID_ID_TOKEN, AuthErrorCode.USER_DISABLED,
            AuthErrorCode.USER_NOT_FOUND);

    private final FirebaseVerifier verifier;
    private final Scheduler scheduler;
    private final Duration timeout;

    public FirebaseTokenCheck(FirebaseVerifier verifier, Scheduler scheduler, Duration timeout) {
        this.verifier = verifier;
        this.scheduler = scheduler;
        this.timeout = timeout;
    }

    @Override
    public Mono<TokenVerdict> check(String token) {
        return Mono.fromCallable(() -> verdictOf(verifier.verify(token)))
                .subscribeOn(scheduler)
                .timeout(timeout)
                .onErrorResume(e -> Mono.just(failed(e)));
    }

    private static TokenVerdict verdictOf(String uid) {
        return uid == null || uid.isBlank() ? new TokenVerdict.Inactive("no-subject") : new TokenVerdict.Active(uid);
    }

    private static TokenVerdict failed(Throwable e) {
        if (e instanceof FirebaseAuthException f && f.getAuthErrorCode() != null
                && INACTIVE.contains(f.getAuthErrorCode())) {
            return new TokenVerdict.Inactive("inactive");
        }
        log.error("Firebase token check unavailable: {}", e.getClass().getSimpleName());
        return new TokenVerdict.Unavailable("firebase");
    }
}
