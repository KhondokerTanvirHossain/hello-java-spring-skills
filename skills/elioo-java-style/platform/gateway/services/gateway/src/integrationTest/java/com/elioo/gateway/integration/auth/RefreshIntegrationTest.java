package com.elioo.gateway.integration.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.client.ReactorResourceFactory;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.web.server.WebSessionServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.session.data.redis.ReactiveRedisSessionRepository;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.util.UriComponentsBuilder;

import com.elioo.gateway.GatewayApplication;
import com.elioo.gateway.auth.GuardedTokenCheck;
import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.FakeKeycloak;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * Single-flight refresh of the session's access token (spec §5.4): refresh tokens are single-use, so
 * however many requests ride one session, on however many replicas, one refresh call is made; the
 * others wait on the session's Redis lock and re-read the session. A refused refresh is followed by one
 * re-read before the session ends; an auth server that cannot answer is 503 and the session is kept.
 */
class RefreshIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String PATH = "/api/v2/appointment/patient/x";
    private static final String SESSION_KEYS = "spring:session:sessions:";
    private static final String LOCK_KEYS = "elioo:gateway:refresh:";
    private static final String CLIENTS_ATTRIBUTE = "sessionAttr:"
            + WebSessionServerOAuth2AuthorizedClientRepository.class.getName() + ".AUTHORIZED_CLIENTS";

    @LocalServerPort
    private int port;

    @Autowired
    private CircuitBreakerRegistry breakers;

    @Autowired
    private ReactiveRedisSessionRepository sessions;

    private final ExecutorService browsers = Executors.newFixedThreadPool(2);

    /** A signed-in session whose access token has expired: the next request on a token route refreshes it. */
    private record Expired(String session, String accessToken, String refreshToken) {}

    @BeforeEach
    void reset() {
        resetServers();
        breakers.circuitBreaker(GuardedTokenCheck.BREAKER_NAME).reset();
        fakeKeycloak.publishKeys();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @AfterEach
    void stopBrowsers() {
        browsers.shutdownNow();
    }

    private URI uri(int at, String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + at + pathAndQuery);
    }

    /** The waits here run past WebTestClient's 5 s default. */
    private WebTestClient browser() {
        return client.mutate().responseTimeout(Duration.ofSeconds(15)).build();
    }

    /** Sign-in as "u1"; Keycloak's access token expired a minute ago (expires_in 1: Spring reads the lifetime from it). */
    private Expired signInExpired() {
        EntityExchangeResult<byte[]> start = client.get().uri(uri(port, "/oauth2/authorization/keycloak")).exchange()
                .expectStatus().isFound().expectBody().returnResult();
        Map<String, String> query = UriComponentsBuilder.fromUri(start.getResponseHeaders().getLocation()).build()
                .getQueryParams().toSingleValueMap();
        String accessToken = fakeKeycloak.signAccessToken("u1", Duration.ofMinutes(-1));
        String refreshToken = "refresh-" + UUID.randomUUID();
        String nonce = URLDecoder.decode(query.get("nonce"), StandardCharsets.UTF_8);
        fakeKeycloak.stubSignIn(accessToken, refreshToken, fakeKeycloak.signIdToken(nonce, "u1"), "u1", 1);

        EntityExchangeResult<byte[]> callback = client.get()
                .uri(uri(port, "/login/oauth2/code/keycloak?code=c&state=" + query.get("state")))
                .cookie("SESSION", cookie(start, "SESSION").getValue()).exchange()
                .expectStatus().isFound().expectBody().returnResult();
        return new Expired(cookie(callback, "SESSION").getValue(), accessToken, refreshToken);
    }

    private static ResponseCookie cookie(EntityExchangeResult<?> result, String name) {
        ResponseCookie cookie = result.getResponseCookies().getFirst(name);
        assertThat(cookie).as("Set-Cookie " + name).isNotNull();
        return cookie;
    }

    private static List<LoggedRequest> refreshCalls() {
        return keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.TOKEN_PATH))
                .withRequestBody(containing("grant_type=refresh_token")));
    }

    private static List<LoggedRequest> introspections() {
        return keycloak.findAll(postRequestedFor(urlEqualTo(FakeKeycloak.INTROSPECT_PATH)));
    }

    private static List<String> relayedBearers() {
        return appointment.findAll(anyRequestedFor(anyUrl())).stream()
                .map(call -> call.getHeader(HttpHeaders.AUTHORIZATION)).toList();
    }

    private static String redisCli(String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "redis-cli";
        System.arraycopy(args, 0, command, 1, args.length);
        return redis.execInContainer(command).getStdout().trim();
    }

    private static boolean sessionExists(String id) throws Exception {
        return "1".equals(redisCli("EXISTS", SESSION_KEYS + id));
    }

    private EntityExchangeResult<byte[]> get(WebTestClient on, int at, String session) {
        return on.get().uri(uri(at, PATH)).cookie("SESSION", session).exchange().expectBody().returnResult();
    }

    /** Both requests leave together, each on its own thread. */
    private List<EntityExchangeResult<byte[]>> inParallel(WebTestClient first, int firstPort, WebTestClient second,
            int secondPort, String session) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<EntityExchangeResult<byte[]>> one = CompletableFuture.supplyAsync(() -> {
            ready.countDown();
            await(go);
            return get(first, firstPort, session);
        }, browsers);
        CompletableFuture<EntityExchangeResult<byte[]>> two = CompletableFuture.supplyAsync(() -> {
            ready.countDown();
            await(go);
            return get(second, secondPort, session);
        }, browsers);
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        return List.of(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void expiredSessionTokenIsRefreshedBeforeTheCheck() throws Exception {
        Expired session = signInExpired();
        String fresh = activeToken("u1");
        fakeKeycloak.stubRefresh(session.refreshToken(), fresh, "refresh-2", Duration.ZERO);

        assertThat(get(browser(), port, session.session()).getStatus().value()).isEqualTo(200);

        assertThat(refreshCalls()).hasSize(1);
        assertThat(refreshCalls().get(0).getBodyAsString()).contains("refresh_token=" + session.refreshToken());
        assertThat(refreshCalls().get(0).getHeader(HttpHeaders.AUTHORIZATION)).startsWith("Basic ");
        assertThat(introspections()).hasSize(1);
        assertThat(introspections().get(0).getBodyAsString()).contains("token=" + fresh)
                .doesNotContain(session.accessToken());
        assertThat(relayedBearers()).containsExactly("Bearer " + fresh);

        // The new tokens are in Redis: the next request (on a session read afresh) needs no refresh.
        assertThat(get(browser(), port, session.session()).getStatus().value()).isEqualTo(200);
        assertThat(refreshCalls()).hasSize(1);
        assertThat(relayedBearers()).containsExactly("Bearer " + fresh, "Bearer " + fresh);
        assertThat(redisCli("EXISTS", LOCK_KEYS + session.session())).as("the lock is released").isEqualTo("0");
    }

    @Test
    void twoParallelRequestsRefreshOnce() throws Exception {
        Expired session = signInExpired();
        String fresh = activeToken("u1");
        fakeKeycloak.stubRefresh(session.refreshToken(), fresh, "refresh-2", Duration.ofMillis(300));

        List<EntityExchangeResult<byte[]>> answers = inParallel(browser(), port, browser(), port, session.session());

        assertThat(answers).allSatisfy(answer -> assertThat(answer.getStatus().value()).isEqualTo(200));
        assertThat(refreshCalls()).hasSize(1);
        assertThat(relayedBearers()).containsExactly("Bearer " + fresh, "Bearer " + fresh);
        assertThat(introspections()).allSatisfy(check -> assertThat(check.getBodyAsString()).contains("token=" + fresh));
    }

    @Test
    void twoReplicasRefreshOnce() throws Exception {
        Expired session = signInExpired();
        String fresh = activeToken("u1");
        fakeKeycloak.stubRefresh(session.refreshToken(), fresh, "refresh-2", Duration.ofMillis(300));

        try (ConfigurableApplicationContext replica = secondReplica()) {
            int replicaPort = Integer.parseInt(replica.getEnvironment().getProperty("local.server.port"));
            WebTestClient onReplica = WebTestClient.bindToServer().responseTimeout(Duration.ofSeconds(15)).build();
            warmUp(onReplica, replicaPort);

            List<EntityExchangeResult<byte[]>> answers =
                    inParallel(browser(), port, onReplica, replicaPort, session.session());

            assertThat(answers).allSatisfy(answer -> assertThat(answer.getStatus().value()).isEqualTo(200));
        }
        assertThat(refreshCalls()).hasSize(1);
        assertThat(relayedBearers()).containsExactly("Bearer " + fresh, "Bearer " + fresh);
    }

    /**
     * Another gateway on the same Redis, Keycloak and services, as a second replica is. Its Netty resources
     * are its own: closing it must not dispose the global ones this suite's context runs on.
     */
    private static ConfigurableApplicationContext secondReplica() {
        // Command-line arguments: they win over application.properties, as the suite's own values do.
        String[] arguments = {
            "--server.port=0",
            "--management.server.port=0",
            "--it.appointment.url=" + appointment.baseUrl(),
            "--it.health-record.url=" + healthRecord.baseUrl(),
            "--it.keycloak.url=" + keycloak.baseUrl(),
            "--spring.data.redis.host=" + redis.getHost(),
            "--spring.data.redis.port=" + redis.getMappedPort(6379)
        };
        return new SpringApplicationBuilder(GatewayApplication.class).profiles("it")
                .initializers(context -> context.getBeanFactory().addBeanPostProcessor(new BeanPostProcessor() {
                    @Override
                    public Object postProcessBeforeInitialization(Object bean, String name) {
                        if (bean instanceof ReactorResourceFactory resources) {
                            resources.setUseGlobalResources(false);
                        }
                        return bean;
                    }
                }))
                .run(arguments);
    }

    /** The replica answers, and reads sessions from the suite's Redis: an unknown session is 401, not 503. */
    private static void warmUp(WebTestClient replica, int at) {
        replica.get().uri("http://127.0.0.1:" + at + PATH).cookie("SESSION", "unknown").exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void refreshRejectedThenReReadThenEnded() throws Exception {
        Expired session = signInExpired();
        fakeKeycloak.stubRefreshRejected(session.refreshToken(), Duration.ZERO);

        EntityExchangeResult<byte[]> refused = browser().get().uri(uri(port, PATH)).cookie("SESSION", session.session())
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED").returnResult();

        assertThat(refreshCalls()).hasSize(1);
        assertThat(sessionExists(session.session())).isFalse();
        assertThat(cookie(refused, "SESSION").getMaxAge().isZero()).as("the browser drops the cookie").isTrue();
        assertThat(introspections()).isEmpty();
        assertThat(relayedBearers()).isEmpty();
        browser().get().uri(uri(port, PATH)).cookie("SESSION", session.session()).exchange()
                .expectStatus().isUnauthorized();
        assertThat(refreshCalls()).hasSize(1);
    }

    @Test
    void refreshRejectedButOtherReplicaRefreshed() throws Exception {
        Expired session = signInExpired();
        fakeKeycloak.stubRefreshRejected(session.refreshToken(), Duration.ofMillis(1500));
        String fresh = activeToken("u1");

        CompletableFuture<EntityExchangeResult<byte[]>> answer =
                CompletableFuture.supplyAsync(() -> get(browser(), port, session.session()), browsers);
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (refreshCalls().isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(refreshCalls()).as("the refresh is under way").hasSize(1);
        // Before Keycloak's refusal arrives, a fresh token lands in the session (as another replica's would).
        writeSessionToken(session.session(), fresh, "refresh-other");

        EntityExchangeResult<byte[]> served = answer.get(10, TimeUnit.SECONDS);
        assertThat(served.getStatus().value()).isEqualTo(200);
        assertThat(relayedBearers()).containsExactly("Bearer " + fresh);
        assertThat(sessionExists(session.session())).isTrue();
        assertThat(refreshCalls()).hasSize(1);
    }

    /** Writes the session's authorized client as a refresh on another replica would: straight into Redis. */
    @SuppressWarnings("unchecked")
    private void writeSessionToken(String session, String accessToken, String refreshToken) {
        var hash = sessions.getSessionRedisOperations().opsForHash();
        Map<String, OAuth2AuthorizedClient> clients =
                (Map<String, OAuth2AuthorizedClient>) hash.get(SESSION_KEYS + session, CLIENTS_ATTRIBUTE).block();
        assertThat(clients).isNotNull().containsKey("keycloak");
        OAuth2AuthorizedClient stale = clients.get("keycloak");
        Instant now = Instant.now();
        OAuth2AuthorizedClient fresh = new OAuth2AuthorizedClient(stale.getClientRegistration(), stale.getPrincipalName(),
                new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, accessToken, now, now.plusSeconds(300),
                        Set.of("openid")),
                new OAuth2RefreshToken(refreshToken, now));
        Map<String, OAuth2AuthorizedClient> updated = new HashMap<>(clients);
        updated.put("keycloak", fresh);
        hash.put(SESSION_KEYS + session, CLIENTS_ATTRIBUTE, updated).block();
    }

    @Test
    void tokenEndpointDownIs503AndSessionKept() throws Exception {
        Expired session = signInExpired();
        String tokenRefresh = "grant_type=refresh_token";

        // 5xx, a dropped connection, and no answer within the token endpoint's 2 s budget: each 503.
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.TOKEN_PATH)).withRequestBody(containing(tokenRefresh))
                .willReturn(aResponse().withStatus(500).withBody("down")));
        assertUnavailable(session.session());
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.TOKEN_PATH)).withRequestBody(containing(tokenRefresh))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertUnavailable(session.session());
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.TOKEN_PATH)).withRequestBody(containing(tokenRefresh))
                .willReturn(aResponse().withFixedDelay(3000).withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"late\",\"token_type\":\"Bearer\",\"expires_in\":300}")));
        long started = System.nanoTime();
        assertUnavailable(session.session());
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2900));

        assertThat(sessionExists(session.session())).isTrue();
        assertThat(introspections()).isEmpty();
        assertThat(relayedBearers()).isEmpty();
        // Keycloak is back: the same session refreshes with the refresh token it kept.
        String fresh = activeToken("u1");
        fakeKeycloak.stubRefresh(session.refreshToken(), fresh, "refresh-2", Duration.ZERO);
        assertThat(get(browser(), port, session.session()).getStatus().value()).isEqualTo(200);
        assertThat(relayedBearers()).containsExactly("Bearer " + fresh);
    }

    private void assertUnavailable(String session) {
        browser().get().uri(uri(port, PATH)).cookie("SESSION", session).exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "10")
                .expectBody().jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
    }

    /**
     * Review Focus 4: a replica died holding the session's lock. The request that finds it waits, at most
     * the lock's 5 s, finds no fresh token and answers 503; once the lock has expired the next request
     * takes it and refreshes.
     */
    @Test
    void staleLockExpiresAndNextRequestRefreshes() throws Exception {
        Expired session = signInExpired();
        String fresh = activeToken("u1");
        fakeKeycloak.stubRefresh(session.refreshToken(), fresh, "refresh-2", Duration.ZERO);
        redisCli("SET", LOCK_KEYS + session.session(), "dead-replica", "PX", "5000");

        long started = System.nanoTime();
        assertUnavailable(session.session());
        Duration waited = Duration.ofNanos(System.nanoTime() - started);
        assertThat(waited).isGreaterThan(Duration.ofSeconds(4)).isLessThan(Duration.ofSeconds(6));
        assertThat(refreshCalls()).isEmpty();

        assertThat(get(browser(), port, session.session()).getStatus().value()).isEqualTo(200);
        assertThat(refreshCalls()).hasSize(1);
        assertThat(relayedBearers()).containsExactly("Bearer " + fresh);
        assertThat(sessionExists(session.session())).isTrue();
    }

    /** F24: a lock still held when the 5 s wait ends (not the dead replica's: a live one's) is one more try, then 503. */
    @Test
    void lockHeldPastTheWaitIs503() throws Exception {
        Expired session = signInExpired();
        redisCli("SET", LOCK_KEYS + session.session(), "busy-replica", "PX", "8000");

        long started = System.nanoTime();
        assertUnavailable(session.session());
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(6));
        assertThat(refreshCalls()).isEmpty();
        assertThat(redisCli("GET", LOCK_KEYS + session.session())).as("another's lock is never released")
                .isEqualTo("busy-replica");
        assertThat(sessionExists(session.session())).isTrue();
    }

    /** The code exchange shares the token endpoint's budget: Keycloak unreachable at the callback is 503, not 401 or 502. */
    @Test
    void signInCallbackWithTokenEndpointDownIs503() {
        EntityExchangeResult<byte[]> start = client.get().uri(uri(port, "/oauth2/authorization/keycloak")).exchange()
                .expectStatus().isFound().expectBody().returnResult();
        String state = UriComponentsBuilder.fromUri(start.getResponseHeaders().getLocation()).build()
                .getQueryParams().getFirst("state");
        keycloak.stubFor(post(urlEqualTo(FakeKeycloak.TOKEN_PATH))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        browser().get().uri(uri(port, "/login/oauth2/code/keycloak?code=c&state=" + state))
                .cookie("SESSION", cookie(start, "SESSION").getValue()).exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "10")
                .expectBody().jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
    }

    /**
     * A sign-in whose code exchange succeeds, then {@code breakKeycloak} breaks one of the callback's other calls:
     * the callback must answer 503 with Retry-After, like the code exchange, never 401 or a bare 500.
     */
    private void assertCallbackIs503When(Runnable breakKeycloak) {
        EntityExchangeResult<byte[]> start = client.get().uri(uri(port, "/oauth2/authorization/keycloak")).exchange()
                .expectStatus().isFound().expectBody().returnResult();
        Map<String, String> query = UriComponentsBuilder.fromUri(start.getResponseHeaders().getLocation()).build()
                .getQueryParams().toSingleValueMap();
        String nonce = URLDecoder.decode(query.get("nonce"), StandardCharsets.UTF_8);
        fakeKeycloak.stubSignIn(activeToken("u1"), "refresh-" + UUID.randomUUID(), fakeKeycloak.signIdToken(nonce, "u1"), "u1");
        breakKeycloak.run();

        browser().get().uri(uri(port, "/login/oauth2/code/keycloak?code=c&state=" + query.get("state")))
                .cookie("SESSION", cookie(start, "SESSION").getValue()).exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "10")
                .expectBody().jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
    }

    /** Userinfo is on the token endpoint's budget: Keycloak failing there is 503, not the 401 of a refused sign-in. */
    @Test
    void signInCallbackWithUserInfoDownIs503() {
        assertCallbackIs503When(() -> keycloak.stubFor(com.github.tomakehurst.wiremock.client.WireMock
                .get(urlEqualTo(FakeKeycloak.USERINFO_PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))));
    }

    @Test
    void signInCallbackWithUserInfo5xxIs503() {
        assertCallbackIs503When(() -> keycloak.stubFor(com.github.tomakehurst.wiremock.client.WireMock
                .get(urlEqualTo(FakeKeycloak.USERINFO_PATH)).willReturn(aResponse().withStatus(503))));
    }

    /** The ID token's key set is on the token endpoint's budget too: a hang is cut and answered 503. */
    @Test
    void signInCallbackWithKeySetHangingIs503() {
        assertCallbackIs503When(() -> keycloak.stubFor(com.github.tomakehurst.wiremock.client.WireMock
                .get(urlEqualTo(FakeKeycloak.CERTS_PATH)).willReturn(aResponse().withFixedDelay(8000)
                        .withHeader("Content-Type", "application/json").withBody(fakeKeycloak.keySetJson()))));
    }
}
