package com.elioo.gateway.integration.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.elioo.gateway.auth.firebase.FirebaseVerifier;
import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/**
 * A Firebase system on the real chains: no auth host and no sessions, so every request that needs a
 * token is checked as a bearer, a {@code SESSION} cookie or not, and a blank token never reaches Firebase.
 */
@TestPropertySource(properties = {
    "elioo.gateway.auth.provider=firebase",
    "elioo.gateway.auth.firebase.project-id=demo-project"
})
class FirebaseChainsIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";

    @MockitoBean
    private FirebaseVerifier verifier;

    @BeforeEach
    void setUp() throws Exception {
        resetServers();
        reset(verifier);
        when(verifier.verify("good-token")).thenReturn("fb-user-1");
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @Test
    void verifiedTokenIsRelayedWithItsUid() throws Exception {
        client.get().uri(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer good-token").exchange()
                .expectStatus().isOk();

        var received = appointment.findAll(anyRequestedFor(anyUrl())).get(0).getHeaders();
        assertThat(received.getHeader(HttpHeaders.AUTHORIZATION).values()).containsExactly("Bearer good-token");
        assertThat(received.getHeader("baggage").values()).containsExactly("userId=fb-user-1");
        verify(verifier, times(1)).verify("good-token");
    }

    @Test
    void sessionCookieDoesNotSkipTheCheck() throws Exception {
        client.get().uri(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer good-token").cookie("SESSION", "s1")
                .exchange().expectStatus().isOk();
        client.get().uri(PATH).cookie("SESSION", "s1").exchange().expectStatus().isUnauthorized();

        verify(verifier, times(1)).verify("good-token");
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).hasSize(1);
    }

    @Test
    void missingOrBlankTokenIs401AndNeverReachesFirebase() throws Exception {
        for (String value : new String[] {"Bearer", "Bearer ", "Basic dXNlcjpwYXNz"}) {
            client.get().uri(PATH).header(HttpHeaders.AUTHORIZATION, value).exchange()
                    .expectStatus().isUnauthorized()
                    .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
        }
        client.get().uri(PATH).exchange().expectStatus().isUnauthorized();

        verify(verifier, never()).verify(anyString());
        assertThat(appointment.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void postWithSessionCookieNeedsNoCsrfToken() throws Exception {
        client.post().uri(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer good-token").cookie("SESSION", "s1")
                .bodyValue("{}").exchange().expectStatus().isOk();
    }

    /** Web sign-in is Keycloak's: on a Firebase system its paths are nobody's, and no session is started. */
    @Test
    void noWebSignInOrLogout() {
        var start = client.get().uri("/oauth2/authorization/keycloak").exchange()
                .expectStatus().isNotFound()
                .expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectBody().returnResult();
        client.post().uri("/logout").exchange().expectStatus().isNotFound();

        assertThat(start.getResponseCookies()).doesNotContainKey("SESSION");
    }
}
