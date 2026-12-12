package com.elioo.appointment.core.config;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.client.ReactorClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import io.micrometer.core.instrument.Metrics;
import io.netty.handler.timeout.ReadTimeoutException;
import reactor.netty.resources.ConnectionProvider;

/**
 * The kit's {@code RestClient.Builder} (GUIDE §9 pool rule): a pool that is full refuses at once
 * instead of queueing forever, a silent downstream fails at the response timeout, and an idle or old
 * connection is closed instead of reused. Every failure
 * reaches the adapter as Spring's {@link ResourceAccessException}, which it maps to
 * {@code AppException(DOWNSTREAM_UNAVAILABLE)} (accepted: P6). Upper bounds are generous; lower
 * bounds only where they prove the timeout, not an early failure, did the work.
 */
@DisplayName("HTTP client")
class HttpClientConfigTest {

    // Reactor Pool's exceptions, by simple name: Reactor Netty shades the library into an internal package.
    private static final String POOL_FULL = "PoolAcquirePendingLimitException";
    private static final String POOL_WAIT_TIMED_OUT = "PoolAcquireTimeoutException";

    /** Stands for the personal or health data a downstream's error body may carry (P30, P33). */
    private static final String BODY_MARKER = "body-marker-patient-diagnosis";

    private static final WireMockServer DOWNSTREAM =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(HttpClientConfig.class);

    @BeforeAll
    static void start() {
        DOWNSTREAM.start();
        DOWNSTREAM.stubFor(get(urlEqualTo("/held")).willReturn(aResponse().withBody("held").withFixedDelay(2000)));
        DOWNSTREAM.stubFor(get(urlEqualTo("/hung")).willReturn(aResponse().withBody("hung").withFixedDelay(3000)));
        DOWNSTREAM.stubFor(get(urlEqualTo("/quick")).willReturn(aResponse().withBody("quick")));
        DOWNSTREAM.stubFor(get(urlEqualTo("/refused")).willReturn(aResponse().withStatus(422)
                .withHeader("Content-Type", "application/json").withBody("{\"detail\":\"" + BODY_MARKER + "\"}")));
        DOWNSTREAM.stubFor(get(urlEqualTo("/broken")).willReturn(aResponse().withStatus(503)
                .withHeader("Content-Type", "text/plain").withBody(BODY_MARKER)));
    }

    @AfterAll
    static void stop() {
        DOWNSTREAM.stop();
    }

    private static String[] pool(int maxConnections, int pendingAcquireMaxCount, String connectTimeout, String responseTimeout) {
        return new String[] {
            "elioo.http-client.max-connections=" + maxConnections,
            "elioo.http-client.pending-acquire-max-count=" + pendingAcquireMaxCount,
            "elioo.http-client.connect-timeout=" + connectTimeout,
            "elioo.http-client.response-timeout=" + responseTimeout
        };
    }

    private static String call(RestClient client, String path) {
        return client.get().uri(path).retrieve().body(String.class);
    }

    /** Holds the pool's one connection with a call the downstream answers in 2 s; returns once WireMock has it. */
    private static Future<String> holdTheConnection(ExecutorService executor, RestClient client) throws InterruptedException {
        int before = DOWNSTREAM.countRequestsMatching(getRequestedFor(urlEqualTo("/held")).build()).getCount();
        Future<String> held = executor.submit(() -> call(client, "/held"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (DOWNSTREAM.countRequestsMatching(getRequestedFor(urlEqualTo("/held")).build()).getCount() == before) {
            assertThat(System.nanoTime()).as("the held call reached the downstream").isLessThan(deadline);
            Thread.sleep(10);
        }
        return held;
    }

    @Test
    @DisplayName("a full pool with no pending slots refuses the next call at once (within 500 ms), as ResourceAccessException")
    void fullPoolRefusesAtOnce() {
        runner.withPropertyValues(pool(1, 0, "2s", "5s")).run(context -> {
            RestClient client = context.getBean(RestClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<String> held = holdTheConnection(executor, client);

                long start = System.nanoTime();
                assertThatThrownBy(() -> call(client, "/quick"))
                        .isInstanceOf(ResourceAccessException.class)
                        .rootCause().extracting(cause -> cause.getClass().getSimpleName())
                        .isEqualTo(POOL_FULL);
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(500));

                assertThat(held.get(5, TimeUnit.SECONDS)).as("the held call is not disturbed").isEqualTo("held");
            }
        });
    }

    @Test
    @DisplayName("a queued call waits no longer than the connect timeout for a connection")
    void queuedCallWaitsAtMostTheConnectTimeout() {
        runner.withPropertyValues(pool(1, 1, "500ms", "5s")).run(context -> {
            RestClient client = context.getBean(RestClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<String> held = holdTheConnection(executor, client);

                long start = System.nanoTime();
                assertThatThrownBy(() -> call(client, "/quick"))
                        .isInstanceOf(ResourceAccessException.class)
                        .rootCause().extracting(cause -> cause.getClass().getSimpleName())
                        .isEqualTo(POOL_WAIT_TIMED_OUT);
                Duration waited = Duration.ofNanos(System.nanoTime() - start);
                assertThat(waited).isGreaterThanOrEqualTo(Duration.ofMillis(400)).isLessThan(Duration.ofMillis(1800));

                assertThat(held.get(5, TimeUnit.SECONDS)).isEqualTo("held");
            }
        });
    }

    @Test
    @DisplayName("a downstream silent past the response timeout fails at about 1 s (3 s delay), as ResourceAccessException")
    void hungDownstreamFailsAtTheResponseTimeout() {
        runner.withPropertyValues(pool(5, 10, "2s", "1s")).run(context -> {
            RestClient client = context.getBean(RestClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();

            long start = System.nanoTime();
            assertThatThrownBy(() -> call(client, "/hung"))
                    .isInstanceOf(ResourceAccessException.class)
                    .hasRootCauseInstanceOf(ReadTimeoutException.class);
            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            assertThat(waited).isGreaterThanOrEqualTo(Duration.ofMillis(900)).isLessThan(Duration.ofMillis(2500));
        });
    }

    @Test
    @DisplayName("a call within the limits answers, and the named pool's gauges exist (measure, then adjust)")
    void callAnswers() {
        runner.withPropertyValues(pool(5, 10, "2s", "5s")).run(context -> {
            RestClient client = context.getBean(RestClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();
            assertThat(call(client, "/quick")).isEqualTo("quick");
            assertThat(Metrics.globalRegistry.find("reactor.netty.connection.provider.max.connections")
                    .tag("name", HttpClientConfig.POOL_NAME).gauge())
                    .as("the pool's max-connections gauge").isNotNull();
        });
    }

    @Test
    @DisplayName("an error status names status, method and URI only: the downstream's body stays out of the message and the logged trace (F14)")
    void errorStatusKeepsTheBodyOutOfTheMessage() {
        runner.withPropertyValues(pool(5, 10, "2s", "5s")).run(context -> {
            RestClient client = context.getBean(RestClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();

            assertThatThrownBy(() -> call(client, "/refused"))
                    .isInstanceOf(HttpClientErrorException.class)
                    .hasMessageStartingWith("422 ").hasMessageEndingWith(" from GET " + DOWNSTREAM.baseUrl() + "/refused")
                    .satisfies(e -> assertBodyKeptOutOfTheLogs((RestClientResponseException) e, 422));
            assertThatThrownBy(() -> call(client, "/broken"))
                    .isInstanceOf(HttpServerErrorException.class)
                    .hasMessage("503 Service Unavailable from GET " + DOWNSTREAM.baseUrl() + "/broken")
                    .satisfies(e -> assertBodyKeptOutOfTheLogs((RestClientResponseException) e, 503));
        });
    }

    /** What a {@code log.error(…, e)} prints (D17 keeps messages) holds no body; the caller can still read it. */
    private static void assertBodyKeptOutOfTheLogs(RestClientResponseException e, int status) {
        assertThat(ThrowableProxyUtil.asString(new ThrowableProxy(e))).as("the logged trace").doesNotContain(BODY_MARKER);
        assertThat(e.getStatusCode().value()).isEqualTo(status);
        assertThat(e.getResponseBodyAsString()).as("the body, for a caller that gives a status a meaning").contains(BODY_MARKER);
    }

    @Test
    @DisplayName("the kit closes idle connections before the 60 s idle timeout of Tomcat and load balancers")
    void idleAndLifeTimesAreBelowTheOtherSide() {
        assertThat(HttpClientConfig.MAX_IDLE_TIME).isLessThan(Duration.ofSeconds(60));
        assertThat(HttpClientConfig.EVICTION_INTERVAL).isLessThanOrEqualTo(HttpClientConfig.MAX_IDLE_TIME);
        assertThat(HttpClientConfig.MAX_LIFE_TIME).isGreaterThan(HttpClientConfig.MAX_IDLE_TIME);
    }

    /** Calls through the kit's own pool and client, with idle and life times short enough to watch; counts channels opened. */
    private static int connectionsOpened(Duration maxIdleTime, Duration maxLifeTime, Duration pause, int calls)
            throws InterruptedException {
        HttpClientProperties properties = new HttpClientProperties(5, 10, Duration.ofSeconds(2), Duration.ofSeconds(5));
        ConnectionProvider provider = HttpClientConfig.connectionProvider(properties, maxIdleTime, maxLifeTime);
        AtomicInteger opened = new AtomicInteger();
        try {
            RestClient client = RestClient.builder()
                    .requestFactory(new ReactorClientHttpRequestFactory(HttpClientConfig.httpClient(provider, properties)
                            .doOnChannelInit((observer, channel, remoteAddress) -> opened.incrementAndGet())))
                    .baseUrl(DOWNSTREAM.baseUrl())
                    .build();
            for (int i = 0; i < calls; i++) {
                if (i > 0) {
                    Thread.sleep(pause.toMillis());
                }
                assertThat(call(client, "/quick")).isEqualTo("quick");
            }
            return opened.get();
        } finally {
            provider.dispose();
        }
    }

    @Test
    @DisplayName("back-to-back calls share one connection; a call after the max idle time opens a new one")
    void idleConnectionIsNotReused() throws InterruptedException {
        assertThat(connectionsOpened(Duration.ofSeconds(30), Duration.ofMinutes(5), Duration.ofMillis(50), 3))
                .as("back-to-back calls share one connection").isEqualTo(1);
        assertThat(connectionsOpened(Duration.ofMillis(200), Duration.ofMinutes(5), Duration.ofMillis(600), 2))
                .as("a call after the idle time opens a new connection").isEqualTo(2);
    }

    @Test
    @DisplayName("a connection open past the max life time is closed, even when it is never idle for long")
    void oldConnectionIsNotReused() throws InterruptedException {
        assertThat(connectionsOpened(Duration.ofSeconds(30), Duration.ofMillis(300), Duration.ofMillis(100), 8))
                .isGreaterThan(1);
    }

    @Test
    @DisplayName("max-connections 0 refuses to start: a pool that can never connect is a typo, not a setting")
    void zeroConnectionsRefusesToStart() {
        runner.withPropertyValues(pool(0, 10, "2s", "5s"))
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("a timeout under 1 ms refuses to start: Netty takes whole milliseconds and reads 0 as no timeout at all")
    void zeroTimeoutRefusesToStart() {
        runner.withPropertyValues(pool(5, 10, "500us", "5s"))
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("connect-timeout must be at least 1ms"));
        runner.withPropertyValues(pool(5, 10, "2s", "500us"))
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("response-timeout must be at least 1ms"));
        runner.withPropertyValues(pool(5, 10, "0s", "5s"))
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("connect-timeout"));
        runner.withPropertyValues(pool(5, 10, "2s", "0s"))
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("response-timeout"));
    }
}
