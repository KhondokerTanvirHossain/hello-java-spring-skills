package com.elioo.gateway.auth.firebase;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.gateway.auth.AuthProperties;
import com.elioo.gateway.auth.TokenCheck;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;

import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Firebase systems (GATEWAY_AUTH_PROVIDER=firebase): the check against Firebase, on a bounded scheduler of
 * its own (32 threads, 1000 queued, 1 s per check). The app is built from the environment's default
 * credentials and FIREBASE_PROJECT_ID. {@code TokenCheckConfig} wraps the check in the breaker every caller gets.
 */
@Configuration
@ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "firebase")
public class FirebaseConfig {

    @Bean(destroyMethod = "dispose")
    public Scheduler firebaseVerifyScheduler() {
        return Schedulers.newBoundedElastic(32, 1000, "elioo-firebase-verify");
    }

    /** Closed with the context, which deletes its FirebaseApp. */
    @Bean
    @ConditionalOnMissingBean
    public FirebaseVerifier firebaseVerifier(AuthProperties properties) throws IOException {
        return verifier(GoogleCredentials.getApplicationDefault(), projectId(properties));
    }

    /**
     * A verifier on a FirebaseApp of its own. FirebaseApp names are JVM-global: a fixed name would refuse a second
     * context in the same JVM (a test suite, a restart in place), so each gets a unique one, and closing the
     * verifier (with its context) deletes the app and its threads.
     */
    static AppVerifier verifier(GoogleCredentials credentials, String projectId) {
        FirebaseApp app = FirebaseApp.initializeApp(FirebaseOptions.builder()
                .setCredentials(credentials)
                .setProjectId(projectId)
                .build(), "elioo-gateway-" + UUID.randomUUID());
        return new AppVerifier(app, FirebaseAuth.getInstance(app));
    }

    /** The verifier and the FirebaseApp it owns. */
    static final class AppVerifier implements FirebaseVerifier, AutoCloseable {

        private final FirebaseApp app;
        private final FirebaseAuth auth;

        private AppVerifier(FirebaseApp app, FirebaseAuth auth) {
            this.app = app;
            this.auth = auth;
        }

        @Override
        public String verify(String token) throws FirebaseAuthException {
            return auth.verifyIdToken(token, true).getUid();
        }

        String appName() {
            return app.getName();
        }

        @Override
        public void close() {
            app.delete();
        }
    }

    @Bean
    public TokenCheck providerTokenCheck(FirebaseVerifier verifier,
            @Qualifier("firebaseVerifyScheduler") Scheduler scheduler, AuthProperties properties) {
        projectId(properties); // refuses to start without a project, whoever supplies the verifier
        return new FirebaseTokenCheck(verifier, scheduler, Duration.ofSeconds(1));
    }

    private static String projectId(AuthProperties properties) {
        String projectId = properties.firebase() == null ? null : properties.firebase().projectId();
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalStateException("FIREBASE_PROJECT_ID is required when GATEWAY_AUTH_PROVIDER=firebase");
        }
        return projectId;
    }
}
