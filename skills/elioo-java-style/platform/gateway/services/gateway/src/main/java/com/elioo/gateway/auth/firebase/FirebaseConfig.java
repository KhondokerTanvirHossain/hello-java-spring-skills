package com.elioo.gateway.auth.firebase;

import java.io.IOException;
import java.time.Duration;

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

    @Bean
    @ConditionalOnMissingBean
    public FirebaseVerifier firebaseVerifier(AuthProperties properties) throws IOException {
        String projectId = projectId(properties);
        FirebaseApp app = FirebaseApp.initializeApp(FirebaseOptions.builder()
                .setCredentials(GoogleCredentials.getApplicationDefault())
                .setProjectId(projectId)
                .build(), "elioo-gateway");
        FirebaseAuth auth = FirebaseAuth.getInstance(app);
        return token -> auth.verifyIdToken(token, true).getUid();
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
