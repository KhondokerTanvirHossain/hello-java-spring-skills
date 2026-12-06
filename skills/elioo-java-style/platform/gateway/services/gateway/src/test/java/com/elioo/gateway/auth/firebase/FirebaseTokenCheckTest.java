package com.elioo.gateway.auth.firebase;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.elioo.gateway.auth.TokenVerdict;
import com.google.firebase.ErrorCode;
import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.FirebaseAuthException;

import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

class FirebaseTokenCheckTest {

    private final Scheduler scheduler = Schedulers.newBoundedElastic(2, 10, "elioo-firebase-verify");

    @AfterEach
    void tearDown() {
        scheduler.dispose();
    }

    private static FirebaseAuthException failure(AuthErrorCode code) {
        return new FirebaseAuthException(ErrorCode.UNKNOWN, "x", null, null, code);
    }

    private TokenVerdict check(FirebaseVerifier verifier, Duration timeout) {
        return new FirebaseTokenCheck(verifier, scheduler, timeout).check("t").block(Duration.ofSeconds(5));
    }

    private TokenVerdict check(FirebaseVerifier verifier) {
        return check(verifier, Duration.ofSeconds(1));
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static FirebaseVerifier failing(AuthErrorCode code) {
        return token -> { throw failure(code); };
    }

    @Test
    void validTokenIsActiveWithUid() {
        assertThat(check(token -> "uid-1")).isEqualTo(new TokenVerdict.Active("uid-1"));
    }

    @Test
    void blankUidIsInactive() {
        assertThat(check(token -> " ")).isInstanceOf(TokenVerdict.Inactive.class);
    }

    @Test
    void revokedIsInactive() {
        assertThat(check(failing(AuthErrorCode.REVOKED_ID_TOKEN))).isInstanceOf(TokenVerdict.Inactive.class);
    }

    @Test
    void expiredIsInactive() {
        assertThat(check(failing(AuthErrorCode.EXPIRED_ID_TOKEN))).isInstanceOf(TokenVerdict.Inactive.class);
    }

    @Test
    void invalidIsInactive() {
        assertThat(check(failing(AuthErrorCode.INVALID_ID_TOKEN))).isInstanceOf(TokenVerdict.Inactive.class);
    }

    @Test
    void disabledUserIsInactive() {
        assertThat(check(failing(AuthErrorCode.USER_DISABLED))).isInstanceOf(TokenVerdict.Inactive.class);
    }

    @Test
    void userNotFoundIsInactive() {
        assertThat(check(failing(AuthErrorCode.USER_NOT_FOUND))).isInstanceOf(TokenVerdict.Inactive.class);
    }

    @Test
    void certificateFetchFailureIsUnavailable() {
        assertThat(check(failing(AuthErrorCode.CERTIFICATE_FETCH_FAILED))).isInstanceOf(TokenVerdict.Unavailable.class);
    }

    @Test
    void failureWithoutAnAuthCodeIsUnavailable() {
        assertThat(check(failing(null))).isInstanceOf(TokenVerdict.Unavailable.class);
    }

    @Test
    void unexpectedExceptionIsUnavailable() {
        assertThat(check(token -> { throw new IllegalStateException("boom"); }))
                .isInstanceOf(TokenVerdict.Unavailable.class);
    }

    @Test
    void slowVerifyIsUnavailableAfterTimeout() {
        long start = System.nanoTime();
        TokenVerdict verdict = check(token -> {
            pause(2000);
            return "uid";
        }, Duration.ofMillis(200));
        assertThat(verdict).isInstanceOf(TokenVerdict.Unavailable.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500));
    }

    @Test
    void fullSchedulerIsUnavailable() {
        Scheduler tiny = Schedulers.newBoundedElastic(1, 1, "elioo-firebase-verify-tiny");
        try {
            FirebaseTokenCheck check = new FirebaseTokenCheck(token -> {
                pause(500);
                return "uid";
            }, tiny, Duration.ofSeconds(2));
            // one running, one queued, the third is rejected
            check.check("a").subscribe();
            check.check("b").subscribe();
            assertThat(check.check("c").block(Duration.ofSeconds(2))).isInstanceOf(TokenVerdict.Unavailable.class);
        } finally {
            tiny.dispose();
        }
    }

    @Test
    void rejectedExecutionIsUnavailable() {
        assertThat(check(token -> { throw new RejectedExecutionException("full"); }))
                .isInstanceOf(TokenVerdict.Unavailable.class);
    }

    @Test
    void verifyNeverRunsOnAnEventLoopThread() {
        AtomicReference<String> thread = new AtomicReference<>();
        check(token -> {
            thread.set(Thread.currentThread().getName());
            return "uid";
        });
        assertThat(thread.get()).startsWith("elioo-firebase-verify");
    }
}
