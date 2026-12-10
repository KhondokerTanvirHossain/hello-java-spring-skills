package com.elioo.gateway.integration.limit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/**
 * The four layers on the real application, with small buckets: per IP 12 a minute, credential
 * submissions 2, per user 3, and one configured route at 2 a minute (a request costs 60 tokens and 1
 * refills a second, so nothing refills while a test runs). Every test starts with an empty
 * Redis, so each has its own fresh buckets; no proxy is trusted, so every request comes from one client.
 */
@TestPropertySource(properties = {
    "elioo.gateway.rate-limits.ip.replenish-rate=1",
    "elioo.gateway.rate-limits.ip.burst-capacity=720",
    "elioo.gateway.rate-limits.sign-in.replenish-rate=1",
    "elioo.gateway.rate-limits.sign-in.burst-capacity=120",
    "elioo.gateway.rate-limits.user.replenish-rate=1",
    "elioo.gateway.rate-limits.user.burst-capacity=180",
    "elioo.gateway.rate-limits.ip.requested-tokens=60",
    "elioo.gateway.rate-limits.sign-in.requested-tokens=60",
    "elioo.gateway.rate-limits.user.requested-tokens=60"
})
class RateLimitIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String AUTH_HOST = "auth.it.example";
    private static final String TOKEN_PATH = "/api/v2/appointment/patient/x";
    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";
    private static final String LIMITED_PATH = "/api/v2/appointment/public/limited/x";

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void routeLimit(DynamicPropertyRegistry r) {
        r.add("elioo.gateway.services.appointment.rate-limit[GET /api/v2/appointment/public/limited/**].per-user-per-minute",
                () -> "2");
    }

    @BeforeEach
    void reset() {
        flushRedis();
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
        keycloak.stubFor(any(anyUrl()).atPriority(10).willReturn(aResponse().withStatus(200).withBody("kc")));
    }

    @AfterEach
    void clean() {
        flushRedis();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private WebTestClient.ResponseSpec get(String path, String bearer) {
        WebTestClient.RequestHeadersSpec<?> request = client.get().uri(uri(path));
        return (bearer == null ? request : request.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)).exchange();
    }

    @Test
    void ipLayerIs429WithRetryAfter() {
        for (int i = 0; i < 12; i++) {
            get(PUBLIC_PATH, null).expectStatus().isOk();
        }

        get(PUBLIC_PATH, null).expectStatus().isEqualTo(429)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "60")
                .expectHeader().exists("Trace-Id")
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("RATE_LIMITED")
                .jsonPath("$.error.status").isEqualTo(429)
                .jsonPath("$.meta.requestId").isNotEmpty();
    }

    @Test
    void signInLayerOnlyOnCredentialSubmission() {
        String login = "/realms/demo/login-actions/authenticate?session_code=abc";
        for (int i = 0; i < 2; i++) {
            client.post().uri(uri(login)).header("Host", AUTH_HOST).bodyValue("u=x").exchange()
                    .expectStatus().isOk();
        }
        client.post().uri(uri(login)).header("Host", AUTH_HOST).bodyValue("u=x").exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().exists(HttpHeaders.RETRY_AFTER)
                .expectBody().jsonPath("$.error.code").isEqualTo("RATE_LIMITED");

        // Beyond the same count, assets and the token endpoint still pass: layer 1 only.
        for (int i = 0; i < 3; i++) {
            client.get().uri(uri("/resources/abc/login/keycloak/css/login.css")).header("Host", AUTH_HOST).exchange()
                    .expectStatus().isOk();
            client.post().uri(uri("/realms/demo/protocol/openid-connect/token")).header("Host", AUTH_HOST)
                    .bodyValue("grant_type=authorization_code").exchange().expectStatus().isOk();
        }
        // A GET of the login page is not a credential submission either.
        client.get().uri(uri("/realms/demo/login-actions/authenticate?session_code=abc")).header("Host", AUTH_HOST)
                .exchange().expectStatus().isOk();
    }

    @Test
    void userLayerKeysOnSub() {
        String first = activeToken("user-a");
        String second = activeToken("user-b");
        for (int i = 0; i < 3; i++) {
            get(TOKEN_PATH, first).expectStatus().isOk();
        }

        get(TOKEN_PATH, first).expectStatus().isEqualTo(429)
                .expectHeader().exists(HttpHeaders.RETRY_AFTER)
                .expectBody().jsonPath("$.error.code").isEqualTo("RATE_LIMITED");
        // Behind the same IP, another user has a bucket of their own.
        get(TOKEN_PATH, second).expectStatus().isOk();
    }

    /** Tenancy off: the user bucket is keyed on the subject alone, as before tenancy. */
    @Test
    void userKeyIsTheSubjectAlone() throws Exception {
        get(TOKEN_PATH, activeToken("user-k")).expectStatus().isOk();

        assertThat(redis.execInContainer("redis-cli", "keys", "*").getStdout())
                .contains("request_rate_limiter.{user.user:user-k}.tokens");
    }

    @Test
    void routeLayerAppliesOnlyToConfiguredRoute() {
        for (int i = 0; i < 2; i++) {
            get(LIMITED_PATH, null).expectStatus().isOk();
        }
        get(LIMITED_PATH, null).expectStatus().isEqualTo(429)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "30")
                .expectBody().jsonPath("$.error.code").isEqualTo("RATE_LIMITED");

        for (int i = 0; i < 4; i++) {
            get(PUBLIC_PATH, null).expectStatus().isOk();
        }
    }

    /**
     * Redis paused for the suite's shared container (stopping it would take Redis from every later test): it
     * hangs rather than refuses, and every layer gives up after 200 ms and lets the request through.
     */
    @Test
    void redisDownLetsTrafficThrough() {
        String bearer = activeToken("user-c");
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            long started = System.nanoTime();
            for (int i = 0; i < 5; i++) {
                get(TOKEN_PATH, bearer).expectStatus().isOk();
            }
            // Three layers, at most 200 ms each, five requests: far from a hung gateway.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(8));
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }
    }

    @Test
    void xForwardedForCannotPickTheBucket() {
        for (int i = 0; i < 12; i++) {
            client.get().uri(uri(PUBLIC_PATH)).header("X-Forwarded-For", "203.0.113." + i).exchange()
                    .expectStatus().isOk();
        }

        client.get().uri(uri(PUBLIC_PATH)).header("X-Forwarded-For", "203.0.113.200").exchange()
                .expectStatus().isEqualTo(429);
    }
}
