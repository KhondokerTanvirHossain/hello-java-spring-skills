package com.elioo.audit.console;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.assertj.core.api.AbstractThrowableAssert;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.client.RestClient;

import com.elioo.audit.core.config.HttpClientConfig;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.netty.handler.timeout.ReadTimeoutException;

/**
 * The console's sign-in calls to the identity provider (token, key set, userinfo) run on the kit's pool, so an identity
 * provider that stays silent fails the call at {@code elioo.http-client.response-timeout} (1 s here), not after its own
 * delay (5 s) or never. Spring Security's own clients would wait the whole delay: the userinfo and token clients have no
 * response timeout, the key set's has 30 s. The userinfo and key-set calls are observed on the registry given, as the
 * builder's calls are.
 */
@DisplayName("Console OIDC clients")
class ConsoleOidcClientsTest {

    private static final WireMockServer IDP =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());
    private static final int SILENCE_MILLIS = 5000;
    private static final String REDIRECT = "http://127.0.0.1/login/oauth2/code/keycloak";
    private static final Instant ISSUED = Instant.parse("2026-12-14T08:00:00Z");
    private static final String TOKEN_RESPONSE = "{\"access_token\":\"access-1\",\"token_type\":\"Bearer\",\"expires_in\":300}";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(HttpClientConfig.class)
            .withPropertyValues("elioo.http-client.max-connections=5", "elioo.http-client.pending-acquire-max-count=10",
                    "elioo.http-client.connect-timeout=2s", "elioo.http-client.response-timeout=1s");

    @BeforeAll
    static void start() {
        IDP.start();
        IDP.stubFor(get(urlEqualTo("/silent/userinfo")).willReturn(aResponse().withFixedDelay(SILENCE_MILLIS)
                .withHeader("Content-Type", "application/json").withBody("{\"sub\":\"auditor-1\"}")));
        IDP.stubFor(get(urlEqualTo("/silent/certs")).willReturn(aResponse().withFixedDelay(SILENCE_MILLIS)
                .withHeader("Content-Type", "application/json").withBody("{\"keys\":[]}")));
        IDP.stubFor(post(urlEqualTo("/silent/token")).willReturn(aResponse().withFixedDelay(SILENCE_MILLIS)
                .withHeader("Content-Type", "application/json").withBody(TOKEN_RESPONSE)));
        IDP.stubFor(get(urlEqualTo("/quick/userinfo")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("{\"sub\":\"auditor-1\"}")));
        IDP.stubFor(post(urlEqualTo("/quick/token")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody(TOKEN_RESPONSE)));
    }

    @AfterAll
    static void stop() {
        IDP.stop();
    }

    @Test
    @DisplayName("a silent userinfo endpoint fails the call at the response timeout; one that answers gives the user;"
            + " both calls are observed")
    void userInfoIsBounded() {
        runner.run(context -> {
            ClientHttpRequestFactory factory = context.getBean(ClientHttpRequestFactory.class);
            ClientObservations observations = new ClientObservations();

            assertBounded(() -> ConsoleOidcClients.userInfoService(factory, observations.registry())
                    .loadUser(userRequest("/silent")))
                    .isInstanceOf(OAuth2AuthenticationException.class)
                    .hasRootCauseInstanceOf(ReadTimeoutException.class);
            assertThat(ConsoleOidcClients.userInfoService(factory, observations.registry())
                    .loadUser(userRequest("/quick")).getName())
                    .isEqualTo("auditor-1");
            assertThat(observations.paths).containsExactly("/silent/userinfo", "/quick/userinfo");
        });
    }

    @Test
    @DisplayName("a silent key-set endpoint fails the ID token's check at the response timeout; the fetch is observed")
    void keySetIsBounded() {
        runner.run(context -> {
            ClientHttpRequestFactory factory = context.getBean(ClientHttpRequestFactory.class);
            ClientObservations observations = new ClientObservations();
            String idToken = part("{\"alg\":\"RS256\",\"kid\":\"key-1\"}") + "." + part("{\"sub\":\"auditor-1\"}") + "."
                    + part("not-a-signature");

            assertBounded(() -> ConsoleOidcClients.idTokenDecoders(factory, observations.registry())
                    .createDecoder(registration("/silent"))
                    .decode(idToken))
                    .isInstanceOf(JwtException.class);
            assertThat(observations.paths).containsOnly("/silent/certs");
        });
    }

    @Test
    @DisplayName("a silent token endpoint fails the code's exchange at the response timeout; one that answers gives the"
            + " token, read by the OAuth2 converters")
    void tokenResponseIsBounded() {
        runner.run(context -> {
            RestClient.Builder builder = context.getBean(RestClient.Builder.class);

            assertBounded(() -> ConsoleOidcClients.tokenResponseClient(builder).getTokenResponse(grant("/silent")))
                    .isInstanceOf(OAuth2AuthorizationException.class)
                    .hasRootCauseInstanceOf(ReadTimeoutException.class);
            assertThat(ConsoleOidcClients.tokenResponseClient(context.getBean(RestClient.Builder.class))
                    .getTokenResponse(grant("/quick")).getAccessToken().getTokenValue()).isEqualTo("access-1");
        });
    }

    /** The call fails, after the 1 s response timeout and well before the identity provider's 5 s silence ends. */
    private static AbstractThrowableAssert<?, ? extends Throwable> assertBounded(ThrowingCallable call) {
        long start = System.nanoTime();
        AbstractThrowableAssert<?, ? extends Throwable> failure = assertThatThrownBy(call);
        Duration waited = Duration.ofNanos(System.nanoTime() - start);
        assertThat(waited).isGreaterThanOrEqualTo(Duration.ofMillis(900)).isLessThan(Duration.ofMillis(3500));
        return failure;
    }

    private static ClientRegistration registration(String prefix) {
        String base = IDP.baseUrl() + prefix;
        return ClientRegistration.withRegistrationId("keycloak")
                .clientId("audit-console")
                .clientSecret("local-only-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(REDIRECT)
                .scope("openid")
                .authorizationUri(base + "/auth")
                .tokenUri(base + "/token")
                .jwkSetUri(base + "/certs")
                .userInfoUri(base + "/userinfo")
                .userNameAttributeName("sub")
                .issuerUri(base)
                .build();
    }

    private static OAuth2UserRequest userRequest(String prefix) {
        return new OAuth2UserRequest(registration(prefix),
                new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "access-1", ISSUED, ISSUED.plusSeconds(300)));
    }

    private static OAuth2AuthorizationCodeGrantRequest grant(String prefix) {
        ClientRegistration registration = registration(prefix);
        OAuth2AuthorizationRequest request = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri(registration.getProviderDetails().getAuthorizationUri())
                .clientId(registration.getClientId())
                .redirectUri(REDIRECT)
                .state("state-1")
                .build();
        OAuth2AuthorizationResponse response = OAuth2AuthorizationResponse.success("code-1")
                .redirectUri(REDIRECT)
                .state("state-1")
                .build();
        return new OAuth2AuthorizationCodeGrantRequest(registration, new OAuth2AuthorizationExchange(request, response));
    }

    /** Records the path of every client call observed on its registry. */
    private static final class ClientObservations implements ObservationHandler<ClientRequestObservationContext> {

        private final List<String> paths = new CopyOnWriteArrayList<>();

        ObservationRegistry registry() {
            ObservationRegistry registry = ObservationRegistry.create();
            registry.observationConfig().observationHandler(this);
            return registry;
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof ClientRequestObservationContext;
        }

        @Override
        public void onStart(ClientRequestObservationContext context) {
            paths.add(context.getCarrier().getURI().getPath());
        }
    }

    private static String part(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
