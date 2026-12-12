package com.elioo.gateway.auth.firebase;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;

/**
 * FirebaseApp names are JVM-global. Two gateway contexts in one JVM (a test suite, a restart in place) each get an app
 * of their own, where a fixed name refused the second; closing a context deletes its own app and leaves the other's.
 * The credentials are a fixed token: building the app and its auth makes no call to Google.
 */
class FirebaseAppLifecycleTest {

    private static final GoogleCredentials CREDENTIALS = GoogleCredentials.create(new AccessToken("test-only", null));

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(FirebaseVerifier.class, () -> FirebaseConfig.verifier(CREDENTIALS, "demo-project"));

    private static boolean live(String name) {
        return FirebaseApp.getApps().stream().anyMatch(app -> app.getName().equals(name));
    }

    private static String appName(org.springframework.context.ApplicationContext context) {
        return ((FirebaseConfig.AppVerifier) context.getBean(FirebaseVerifier.class)).appName();
    }

    @Test
    void twoContextsInOneJvmEachHaveTheirOwnAppDeletedWithIt() {
        String[] names = new String[2];
        runner.run(first -> {
            assertThat(first).hasNotFailed();
            names[0] = appName(first);
            runner.run(second -> {
                assertThat(second).hasNotFailed();
                names[1] = appName(second);
                assertThat(names[1]).isNotEqualTo(names[0]);
                assertThat(live(names[0])).isTrue();
                assertThat(live(names[1])).isTrue();
            });
            assertThat(live(names[1])).as("deleted with its context").isFalse();
            assertThat(live(names[0])).as("the other context's app is untouched").isTrue();
        });
        assertThat(live(names[0])).as("deleted with its context").isFalse();
    }
}
