package com.elioo.gateway.integration.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.util.UriComponentsBuilder;

import com.elioo.gateway.auth.GuardedTokenCheck;
import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.FakeKeycloak;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.nimbusds.jwt.SignedJWT;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * Web sign-in on a Keycloak system (BFF): the browser holds only the {@code SESSION} cookie and the
 * readable {@code XSRF-TOKEN}; the tokens stay in the Redis session, and the session's access token
 * is introspected and relayed on every request. CSRF guards every unsafe request that rides a
 * session, a bearer header or not; an inactive token or a logout ends the session.
 */
class WebSignInIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";
    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";
    private static final String BASE_URL = "https://app.it.example";
    private static final String SESSION_KEYS = "spring:session:sessions:";

    @LocalServerPort
    private int port;

    @Autowired
    private CircuitBreakerRegistry breakers;

    /** What one sign-in left: the session cookie, the tokens Keycloak gave, and every response the browser saw. */
    private record SignIn(String session, String startSession, String accessToken, String refreshToken,
            String idToken, URI authorization, List<EntityExchangeResult<byte[]>> responses) {}

    @BeforeEach
    void reset() {
        resetServers();
        breakers.circuitBreaker(GuardedTokenCheck.BREAKER_NAME).reset();
        fakeKeycloak.publishKeys();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    private URI uri(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + port + pathAndQuery);
    }

    /** Start, the code exchange (Keycloak answers tokens for "u1"), and the callback; the session's token is active. */
    private SignIn signIn() {
        EntityExchangeResult<byte[]> start = client.get().uri(uri("/oauth2/authorization/keycloak")).exchange()
                .expectStatus().isFound().expectBody().returnResult();
        URI authorization = start.getResponseHeaders().getLocation();
        Map<String, String> raw = rawQuery(authorization);
        String startSession = cookie(start, "SESSION").getValue();

        String accessToken = activeToken("u1");
        String refreshToken = "refresh-" + UUID.randomUUID();
        String idToken = fakeKeycloak.signIdToken(decode(raw.get("nonce")), "u1");
        fakeKeycloak.stubSignIn(accessToken, refreshToken, idToken, "u1");

        EntityExchangeResult<byte[]> callback = client.get()
                .uri(uri("/login/oauth2/code/keycloak?code=c&state=" + raw.get("state")))
                .cookie("SESSION", startSession).exchange()
                .expectStatus().isFound().expectBody().returnResult();
        String session = cookie(callback, "SESSION").getValue();
        return new SignIn(session, startSession, accessToken, refreshToken, idToken, authorization,
                new ArrayList<>(List.of(start, callback)));
    }

    private static ResponseCookie cookie(EntityExchangeResult<?> result, String name) {
        ResponseCookie cookie = result.getResponseCookies().getFirst(name);
        assertThat(cookie).as("Set-Cookie " + name).isNotNull();
        return cookie;
    }

    private static Map<String, String> rawQuery(URI uri) {
        return UriComponentsBuilder.fromUri(uri).build().getQueryParams().toSingleValueMap();
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static List<LoggedRequest> serviceCalls() {
        return appointment.findAll(anyRequestedFor(anyUrl()));
    }

    private static int introspections() {
        return keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH))).size();
    }

    private static boolean sessionExists(String id) throws Exception {
        return "1".equals(redisCli("EXISTS", SESSION_KEYS + id));
    }

    private static int sessionKeyCount() throws Exception {
        String keys = redisCli("--scan", "--pattern", "spring:session:*");
        return keys.isBlank() ? 0 : keys.split("\n").length;
    }

    private static String redisCli(String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "redis-cli";
        System.arraycopy(args, 0, command, 1, args.length);
        return redis.execInContainer(command).getStdout().trim();
    }

    /** A token route's GET on the session; the XSRF-TOKEN cookie it sets is the CSRF token. */
    private EntityExchangeResult<byte[]> getOnSession(String session) {
        return client.get().uri(uri(PATH)).cookie("SESSION", session).exchange()
                .expectStatus().isOk().expectBody().returnResult();
    }

    @Test
    void startRedirectsToPublicAuthorizationWithPkce() {
        EntityExchangeResult<byte[]> start = client.get().uri(uri("/oauth2/authorization/keycloak")).exchange()
                .expectStatus().isFound().expectBody().returnResult();

        URI location = start.getResponseHeaders().getLocation();
        assertThat(location.toString()).startsWith(ISSUER + "/protocol/openid-connect/auth?");
        Map<String, String> query = rawQuery(location);
        assertThat(query).containsEntry("code_challenge_method", "S256").containsKey("code_challenge")
                .containsEntry("response_type", "code").containsEntry("client_id", FakeKeycloak.GATEWAY_CLIENT_ID)
                .containsKeys("state", "nonce");
        assertThat(decode(query.get("redirect_uri"))).isEqualTo(BASE_URL + "/login/oauth2/code/keycloak");
        assertThat(decode(query.get("scope"))).isEqualTo("openid");
        assertThat(keycloak.getAllServeEvents()).as("no call to Keycloak at the start").isEmpty();
    }

    @Test
    void callbackExchangesCodeOnInternalTokenEndpoint() throws Exception {
        SignIn signIn = signIn();

        assertThat(signIn.responses().get(1).getResponseHeaders().getLocation()).isEqualTo(URI.create("/"));
        List<LoggedRequest> exchanges = keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.TOKEN_PATH)));
        assertThat(exchanges).hasSize(1);
        LoggedRequest exchange = exchanges.get(0);
        Map<String, String> form = form(exchange.getBodyAsString());
        assertThat(form).containsEntry("grant_type", "authorization_code").containsEntry("code", "c")
                .containsEntry("redirect_uri", BASE_URL + "/login/oauth2/code/keycloak");
        String expectedBasic = Base64.getEncoder().encodeToString(
                (FakeKeycloak.GATEWAY_CLIENT_ID + ":it-secret").getBytes(StandardCharsets.UTF_8));
        assertThat(exchange.getHeader(HttpHeaders.AUTHORIZATION)).isEqualTo("Basic " + expectedBasic);
        // PKCE: the verifier sent to the token endpoint is the one whose S256 hash the browser carried.
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(form.get("code_verifier").getBytes(StandardCharsets.US_ASCII)));
        assertThat(decode(rawQuery(signIn.authorization()).get("code_challenge"))).isEqualTo(challenge);
    }

    @Test
    void callbackThatMatchesNoPendingSignInIs401Envelope() {
        EntityExchangeResult<byte[]> start = client.get().uri(uri("/oauth2/authorization/keycloak")).exchange()
                .expectStatus().isFound().expectBody().returnResult();

        client.get().uri(uri("/login/oauth2/code/keycloak?code=c&state=forged"))
                .cookie("SESSION", cookie(start, "SESSION").getValue()).exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");

        assertThat(keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.TOKEN_PATH)))).isEmpty();
    }

    private static Map<String, String> form(String body) {
        return Arrays.stream(body.split("&")).map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(pair -> decode(pair[0]), pair -> pair.length > 1 ? decode(pair[1]) : ""));
    }

    @Test
    void sessionCookieAttributes() throws Exception {
        SignIn signIn = signIn();

        ResponseCookie session = cookie(signIn.responses().get(1), "SESSION");
        assertThat(session.isHttpOnly()).isTrue();
        assertThat(session.isSecure()).isTrue();
        assertThat(session.getSameSite()).isEqualTo("Lax");
        assertThat(session.getPath()).isEqualTo("/");
        assertThat(session.getMaxAge().isNegative()).as("a browser-session cookie").isTrue();
        // Idle timeout 30 minutes: Redis expires the session after that long without a request.
        long ttl = Long.parseLong(redisCli("TTL", SESSION_KEYS + signIn.session()));
        assertThat(ttl).isBetween(1700L, 1800L);
    }

    @Test
    void sessionIdChangesAtSignIn() throws Exception {
        SignIn signIn = signIn();

        assertThat(signIn.session()).isNotEqualTo(signIn.startSession());
        assertThat(sessionExists(signIn.session())).isTrue();
        assertThat(sessionExists(signIn.startSession())).isFalse();
    }

    @Test
    void sessionTokenRelayedAsBearerAndIntrospected() throws Exception {
        SignIn signIn = signIn();

        getOnSession(signIn.session());

        assertThat(serviceCalls()).hasSize(1);
        var received = serviceCalls().get(0).getHeaders();
        assertThat(received.getHeader(HttpHeaders.AUTHORIZATION).values()).containsExactly("Bearer " + signIn.accessToken());
        assertThat(received.getHeader("baggage").values()).containsExactly("userId=u1");
        assertThat(received.getHeader(HttpHeaders.COOKIE).isPresent()).as("the session cookie stays at the gateway")
                .isFalse();
        List<LoggedRequest> checks = keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
        assertThat(checks).hasSize(1);
        assertThat(form(checks.get(0).getBodyAsString())).containsEntry("token", signIn.accessToken());
        // F30/G5: the relayed token names both the system's audience and the gateway client.
        assertThat(SignedJWT.parse(signIn.accessToken()).getJWTClaimsSet().getAudience())
                .contains(FakeKeycloak.SYSTEM_AUDIENCE, FakeKeycloak.GATEWAY_CLIENT_ID);
    }

    @Test
    void noTokenInAnyResponseToTheBrowser() {
        SignIn signIn = signIn();
        List<EntityExchangeResult<byte[]>> responses = signIn.responses();
        EntityExchangeResult<byte[]> api = getOnSession(signIn.session());
        responses.add(api);
        String xsrf = cookie(api, "XSRF-TOKEN").getValue();
        EntityExchangeResult<byte[]> logout = client.post().uri(uri("/logout")).cookie("SESSION", signIn.session())
                .cookie("XSRF-TOKEN", xsrf).header("X-XSRF-TOKEN", xsrf).exchange()
                .expectStatus().isFound().expectBody().returnResult();

        for (EntityExchangeResult<byte[]> response : responses) {
            String seen = everything(response);
            assertThat(seen).doesNotContain(signIn.accessToken()).doesNotContain(signIn.refreshToken())
                    .doesNotContain(signIn.idToken());
        }
        // Logout: the ID token goes back to Keycloak as id_token_hint (RP-initiated logout), only in Location.
        assertThat(everything(logout)).doesNotContain(signIn.accessToken()).doesNotContain(signIn.refreshToken());
        HttpHeaders withoutLocation = new HttpHeaders();
        logout.getResponseHeaders().forEach((name, values) -> {
            if (!HttpHeaders.LOCATION.equalsIgnoreCase(name)) {
                withoutLocation.addAll(name, values);
            }
        });
        assertThat(withoutLocation.toString()).doesNotContain(signIn.idToken());
        assertThat(decode(rawQuery(logout.getResponseHeaders().getLocation()).get("id_token_hint")))
                .isEqualTo(signIn.idToken());
    }

    private static String everything(EntityExchangeResult<byte[]> response) {
        byte[] body = response.getResponseBodyContent();
        return response.getResponseHeaders().toString() + "\n" + (body == null ? "" : new String(body, StandardCharsets.UTF_8));
    }

    @Test
    void unsafeMethodWithoutCsrfIs403Envelope() {
        SignIn signIn = signIn();

        client.post().uri(uri(PATH)).cookie("SESSION", signIn.session()).bodyValue("{}").exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
        String xsrf = cookie(getOnSession(signIn.session()), "XSRF-TOKEN").getValue();
        client.post().uri(uri(PATH)).cookie("SESSION", signIn.session()).cookie("XSRF-TOKEN", xsrf)
                .header("X-XSRF-TOKEN", "not-" + xsrf).bodyValue("{}").exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");

        assertThat(serviceCalls()).as("only the GET that fetched the CSRF cookie").hasSize(1);
    }

    @Test
    void unsafeMethodWithCsrfHeaderPasses() {
        SignIn signIn = signIn();
        EntityExchangeResult<byte[]> get = getOnSession(signIn.session());
        ResponseCookie xsrf = cookie(get, "XSRF-TOKEN");
        assertThat(xsrf.isHttpOnly()).as("the web app reads it").isFalse();

        client.post().uri(uri(PATH)).cookie("SESSION", signIn.session()).cookie("XSRF-TOKEN", xsrf.getValue())
                .header("X-XSRF-TOKEN", xsrf.getValue()).bodyValue("{}").exchange()
                .expectStatus().isOk();

        assertThat(serviceCalls()).hasSize(2);
        assertThat(serviceCalls().get(1).getHeaders().getHeader(HttpHeaders.AUTHORIZATION).values())
                .containsExactly("Bearer " + signIn.accessToken());
    }

    @Test
    void bearerHeaderWithSessionCookieStillNeedsCsrf() {
        SignIn signIn = signIn();
        String other = activeToken("someone-else");

        // GET: the session's token is checked and relayed; the client's own bearer is never checked or relayed.
        EntityExchangeResult<byte[]> get = client.get().uri(uri(PATH)).cookie("SESSION", signIn.session())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + other).exchange()
                .expectStatus().isOk().expectBody().returnResult();
        assertThat(serviceCalls()).hasSize(1);
        var received = serviceCalls().get(0).getHeaders();
        assertThat(received.getHeader(HttpHeaders.AUTHORIZATION).values()).containsExactly("Bearer " + signIn.accessToken());
        assertThat(received.getHeader("baggage").values()).containsExactly("userId=u1");
        List<LoggedRequest> checks = keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
        assertThat(checks).hasSize(1);
        assertThat(checks.get(0).getBodyAsString()).doesNotContain(other);

        // POST without the CSRF token: refused, though it carries a bearer.
        client.post().uri(uri(PATH)).cookie("SESSION", signIn.session())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + other).bodyValue("{}").exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
        assertThat(serviceCalls()).hasSize(1);
    }

    @Test
    void bearerHeaderWithSessionCookieAndCsrfRelaysTheSessionsToken() {
        SignIn signIn = signIn();
        String other = activeToken("someone-else");
        String xsrf = cookie(getOnSession(signIn.session()), "XSRF-TOKEN").getValue();

        client.post().uri(uri(PATH)).cookie("SESSION", signIn.session()).cookie("XSRF-TOKEN", xsrf)
                .header("X-XSRF-TOKEN", xsrf).header(HttpHeaders.AUTHORIZATION, "Bearer " + other)
                .bodyValue("{}").exchange()
                .expectStatus().isOk();

        assertThat(serviceCalls()).hasSize(2);
        var received = serviceCalls().get(1).getHeaders();
        assertThat(received.getHeader(HttpHeaders.AUTHORIZATION).values()).containsExactly("Bearer " + signIn.accessToken());
        assertThat(received.getHeader("baggage").values()).containsExactly("userId=u1");
        assertThat(keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH))))
                .noneMatch(check -> check.getBodyAsString().contains(other));
    }

    @Test
    void bearerWithoutSessionIsCsrfExempt() {
        String token = activeToken("u2");

        client.post().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token).bodyValue("{}").exchange()
                .expectStatus().isOk();

        assertThat(serviceCalls()).hasSize(1);
        assertThat(serviceCalls().get(0).getHeaders().getHeader(HttpHeaders.AUTHORIZATION).values())
                .containsExactly("Bearer " + token);
    }

    @Test
    void inactiveVerdictEndsTheSession() throws Exception {
        SignIn signIn = signIn();
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"active\":false}")));

        EntityExchangeResult<byte[]> refused = client.get().uri(uri(PATH)).cookie("SESSION", signIn.session())
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED").returnResult();

        assertThat(sessionExists(signIn.session())).isFalse();
        assertThat(cookie(refused, "SESSION").getMaxAge().isZero()).as("the browser drops the cookie").isTrue();
        // Even were Keycloak to call the token active again, the ended session holds no token.
        activeToken("u1");
        int before = introspections();
        client.get().uri(uri(PATH)).cookie("SESSION", signIn.session()).exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
        assertThat(introspections()).isEqualTo(before);
        assertThat(serviceCalls()).isEmpty();
    }

    @Test
    void logoutRedirectsToEndSession() throws Exception {
        SignIn signIn = signIn();
        String xsrf = cookie(getOnSession(signIn.session()), "XSRF-TOKEN").getValue();

        EntityExchangeResult<byte[]> logout = client.post().uri(uri("/logout")).cookie("SESSION", signIn.session())
                .cookie("XSRF-TOKEN", xsrf).header("X-XSRF-TOKEN", xsrf).exchange()
                .expectStatus().isFound().expectBody().returnResult();

        URI location = logout.getResponseHeaders().getLocation();
        assertThat(location.toString()).startsWith(ISSUER + "/protocol/openid-connect/logout?");
        Map<String, String> query = rawQuery(location);
        assertThat(location.toString()).contains("id_token_hint=");
        assertThat(decode(query.get("post_logout_redirect_uri"))).isEqualTo(BASE_URL + "/");
        assertThat(sessionExists(signIn.session())).isFalse();
        client.get().uri(uri(PATH)).cookie("SESSION", signIn.session()).exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void formBodyWithCsrfHeaderReachesTheServiceIntact() {
        SignIn signIn = signIn();
        String xsrf = cookie(getOnSession(signIn.session()), "XSRF-TOKEN").getValue();

        client.post().uri(uri(PATH)).cookie("SESSION", signIn.session()).cookie("XSRF-TOKEN", xsrf)
                .header("X-XSRF-TOKEN", xsrf).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .bodyValue("a=1&b=two").exchange()
                .expectStatus().isOk();

        assertThat(serviceCalls()).hasSize(2);
        assertThat(serviceCalls().get(1).getBodyAsString()).isEqualTo("a=1&b=two");
    }

    @Test
    void formBodyWithoutCsrfHeaderIs403() {
        SignIn signIn = signIn();
        String xsrf = cookie(getOnSession(signIn.session()), "XSRF-TOKEN").getValue();

        // The token in the form body does not count outside the gateway's own logout.
        client.post().uri(uri(PATH)).cookie("SESSION", signIn.session()).cookie("XSRF-TOKEN", xsrf)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).bodyValue("_csrf=" + xsrf + "&a=1").exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");

        assertThat(serviceCalls()).as("only the GET that fetched the CSRF cookie").hasSize(1);
    }

    @Test
    void logoutFormPostWithCsrfFieldLogsOut() throws Exception {
        SignIn signIn = signIn();
        String xsrf = cookie(getOnSession(signIn.session()), "XSRF-TOKEN").getValue();

        EntityExchangeResult<byte[]> logout = client.post().uri(uri("/logout")).cookie("SESSION", signIn.session())
                .cookie("XSRF-TOKEN", xsrf).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .bodyValue("_csrf=" + xsrf).exchange()
                .expectStatus().isFound().expectBody().returnResult();

        assertThat(logout.getResponseHeaders().getLocation().toString())
                .startsWith(ISSUER + "/protocol/openid-connect/logout?");
        assertThat(sessionExists(signIn.session())).isFalse();
    }

    @Test
    void logoutWithoutCsrfIs403() throws Exception {
        SignIn signIn = signIn();

        client.post().uri(uri("/logout")).cookie("SESSION", signIn.session()).exchange()
                .expectStatus().isForbidden()
                .expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");

        assertThat(sessionExists(signIn.session())).isTrue();
    }

    @Test
    void anonymousApiCallCreatesNoSession() throws Exception {
        int before = sessionKeyCount();

        for (int i = 0; i < 25; i++) {
            EntityExchangeResult<byte[]> refused = client.get().uri(uri(PATH)).exchange()
                    .expectStatus().isUnauthorized().expectBody().returnResult();
            EntityExchangeResult<byte[]> served = client.post().uri(uri(PUBLIC_PATH)).bodyValue("{}").exchange()
                    .expectStatus().isOk().expectBody().returnResult();
            assertThat(refused.getResponseCookies().getFirst("SESSION")).isNull();
            assertThat(served.getResponseCookies().getFirst("SESSION")).isNull();
        }

        assertThat(sessionKeyCount()).isEqualTo(before);
    }

    /**
     * Redis paused (it hangs rather than refuses) for the suite's shared container: stopping it would
     * take Redis from every later test. Each Redis command gives up after 500 ms.
     */
    @Test
    void redisDownWebIs503MobileUnaffected() throws Exception {
        SignIn signIn = signIn();
        String bearer = activeToken("u3");
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            client.get().uri(uri(PATH)).cookie("SESSION", signIn.session()).exchange()
                    .expectStatus().isEqualTo(503)
                    .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "10")
                    .expectBody().jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
            client.get().uri(uri("/oauth2/authorization/keycloak")).exchange()
                    .expectStatus().isEqualTo(503)
                    .expectBody().jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
            client.get().uri(uri("/login/oauth2/code/keycloak?code=c&state=s")).cookie("SESSION", signIn.session())
                    .exchange()
                    .expectStatus().isEqualTo(503)
                    .expectBody().jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
            client.get().uri(uri(PATH)).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer).exchange()
                    .expectStatus().isOk();
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }

        assertThat(serviceCalls()).hasSize(1);
        assertThat(serviceCalls().get(0).getHeaders().getHeader(HttpHeaders.AUTHORIZATION).values())
                .containsExactly("Bearer " + bearer);
    }
}
