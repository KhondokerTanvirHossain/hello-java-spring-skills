package com.elioo.gateway.auth.firebase;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.session.WebSessionIdResolver;

import com.elioo.gateway.auth.GuardedTokenCheck;
import com.elioo.gateway.auth.TokenCheck;
import com.elioo.gateway.auth.TokenCheckConfig;
import com.elioo.gateway.auth.TokenVerdict;
import com.elioo.gateway.auth.keycloak.KeycloakAuthConfig;
import com.elioo.gateway.auth.keycloak.KeycloakClientRegistrationConfig;
import com.elioo.gateway.auth.keycloak.SessionTokenSource;
import com.elioo.gateway.auth.keycloak.TokenEndpointClient;
import com.elioo.gateway.auth.keycloak.WebSessionConfig;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * A Firebase system starts with none of the Keycloak-only values (GATEWAY_CLIENT_ID, GATEWAY_CLIENT_SECRET,
 * GATEWAY_BASE_URL, KEYCLOAK_*), read from the real application.properties, whose placeholders have no defaults.
 */
class FirebaseSystemContextTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(KeycloakAuthConfig.class, KeycloakClientRegistrationConfig.class,
                    WebSessionConfig.class, FirebaseConfig.class, TokenCheckConfig.class)
            .withBean(CircuitBreakerRegistry.class, CircuitBreakerRegistry::ofDefaults)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(FirebaseVerifier.class, () -> token -> "uid-1");

    @Test
    void firebaseSystemStartsWithoutKeycloakValues() {
        runner.withPropertyValues("elioo.gateway.auth.provider=firebase",
                        "elioo.gateway.auth.firebase.project-id=demo-project")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(WebClient.class);
                    assertThat(context).doesNotHaveBean(ReactiveClientRegistrationRepository.class);
                    assertThat(context).doesNotHaveBean(SessionTokenSource.class);
                    assertThat(context).doesNotHaveBean(ReactiveOAuth2AuthorizedClientManager.class);
                    assertThat(context).doesNotHaveBean(TokenEndpointClient.class);
                    assertThat(context).doesNotHaveBean(WebSessionIdResolver.class);
                    TokenCheck check = context.getBean(TokenCheck.class);
                    assertThat(check).isInstanceOf(GuardedTokenCheck.class);
                    assertThat(check.check("t").block()).isEqualTo(new TokenVerdict.Active("uid-1"));
                });
    }

    @Test
    void firebaseSystemWithoutAProjectIdDoesNotStart() {
        runner.withPropertyValues("elioo.gateway.auth.provider=firebase", "elioo.gateway.auth.firebase.project-id=")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void keycloakSystemStillNeedsItsValues() {
        runner.withPropertyValues("elioo.gateway.auth.provider=keycloak").run(context -> assertThat(context).hasFailed());
    }
}
