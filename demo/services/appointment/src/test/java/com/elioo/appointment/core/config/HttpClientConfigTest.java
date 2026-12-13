package com.elioo.appointment.core.config;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webclient.autoconfigure.WebClientAutoConfiguration;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.handler.timeout.ReadTimeoutException;
import reactor.core.publisher.Mono;

/**
 * The kit's {@code WebClient} connector (GUIDE §9 pool rule): Boot's {@code WebClient.Builder} builds
 * clients on the named pool, a pool that is full refuses at once instead of queueing, and a silent
 * downstream fails at the response timeout. Every failure reaches the adapter as Spring's
 * {@link WebClientRequestException}, which it maps to {@code AppException(DOWNSTREAM_UNAVAILABLE)}
 * (accepted: P6). Upper bounds are generous; lower bounds only where they prove the timeout did the work.
 */
@DisplayName("HTTP client")
class HttpClientConfigTest {

    // Reactor Pool's exception, by simple name: Reactor Netty shades the library into an internal package.
    private static final String POOL_FULL = "PoolAcquirePendingLimitException";

    private static final WireMockServer DOWNSTREAM =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WebClientAutoConfiguration.class))
            .withUserConfiguration(HttpClientConfig.class);

    @BeforeAll
    static void start() {
        DOWNSTREAM.start();
        DOWNSTREAM.stubFor(get(urlEqualTo("/held")).willReturn(aResponse().withBody("held").withFixedDelay(2000)));
        DOWNSTREAM.stubFor(get(urlEqualTo("/hung")).willReturn(aResponse().withBody("hung").withFixedDelay(3000)));
        DOWNSTREAM.stubFor(get(urlEqualTo("/quick")).willReturn(aResponse().withBody("quick")));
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

    private static Mono<String> call(WebClient client, String path) {
        return client.get().uri(path).retrieve().bodyToMono(String.class);
    }

    /** Holds the pool's one connection with a call the downstream answers in 2 s; returns once WireMock has it. */
    private static Mono<String> holdTheConnection(WebClient client) throws InterruptedException {
        int before = DOWNSTREAM.countRequestsMatching(getRequestedFor(urlEqualTo("/held")).build()).getCount();
        Mono<String> held = call(client, "/held").cache();
        held.subscribe(value -> { }, error -> { });
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (DOWNSTREAM.countRequestsMatching(getRequestedFor(urlEqualTo("/held")).build()).getCount() == before) {
            assertThat(System.nanoTime()).as("the held call reached the downstream").isLessThan(deadline);
            Thread.sleep(10);
        }
        return held;
    }

    @Test
    @DisplayName("a full pool with no pending slots refuses the next call at once (within 500 ms), as WebClientRequestException")
    void fullPoolRefusesAtOnce() {
        runner.withPropertyValues(pool(1, 0, "2s", "5s")).run(context -> {
            WebClient client = context.getBean(WebClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();
            Mono<String> held = holdTheConnection(client);

            long start = System.nanoTime();
            assertThatThrownBy(() -> call(client, "/quick").block(Duration.ofSeconds(5)))
                    .isInstanceOf(WebClientRequestException.class)
                    .rootCause().extracting(cause -> cause.getClass().getSimpleName())
                    .isEqualTo(POOL_FULL);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(500));

            assertThat(held.block(Duration.ofSeconds(5))).as("the held call is not disturbed").isEqualTo("held");
        });
    }

    @Test
    @DisplayName("a downstream silent past the response timeout fails at about 1 s (3 s delay), as WebClientRequestException")
    void hungDownstreamFailsAtTheResponseTimeout() {
        runner.withPropertyValues(pool(5, 10, "2s", "1s")).run(context -> {
            WebClient client = context.getBean(WebClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();

            long start = System.nanoTime();
            assertThatThrownBy(() -> call(client, "/hung").block(Duration.ofSeconds(5)))
                    .isInstanceOf(WebClientRequestException.class)
                    .hasRootCauseInstanceOf(ReadTimeoutException.class);
            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            assertThat(waited).isGreaterThanOrEqualTo(Duration.ofMillis(900)).isLessThan(Duration.ofMillis(2500));
        });
    }

    @Test
    @DisplayName("Boot's WebClient.Builder from the context calls on the named pool, and the pool's gauges exist (measure, then adjust)")
    void builderFromTheContextUsesTheNamedPool() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        // Reactor Netty registers its pool gauges in Micrometer's global registry.
        Metrics.addRegistry(meters);
        try {
            runner.withPropertyValues(pool(5, 10, "2s", "5s")).run(context -> {
                WebClient client = context.getBean(WebClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();
                assertThat(call(client, "/quick").block(Duration.ofSeconds(5))).isEqualTo("quick");
                assertThat(meters.find("reactor.netty.connection.provider.max.connections")
                        .tag("name", HttpClientPool.POOL_NAME).gauge())
                        .as("the pool's max-connections gauge").isNotNull();
            });
        } finally {
            Metrics.removeRegistry(meters);
        }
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
