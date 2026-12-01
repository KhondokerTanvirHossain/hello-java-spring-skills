package {{root}}.core.config;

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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.netty.handler.timeout.ReadTimeoutException;

/**
 * The kit's {@code RestClient.Builder} (GUIDE §9 pool rule): a pool that is full refuses at once
 * instead of queueing forever, and a hung downstream fails at the response timeout. Every failure
 * reaches the adapter as Spring's {@link ResourceAccessException}, which it maps to
 * {@code AppException(DOWNSTREAM_UNAVAILABLE)} (accepted: P6). Upper bounds are generous; lower
 * bounds only where they prove the timeout, not an early failure, did the work.
 */
@DisplayName("HTTP client")
class HttpClientConfigTest {

    // Reactor Pool's exceptions, by simple name: Reactor Netty shades the library into an internal package.
    private static final String POOL_FULL = "PoolAcquirePendingLimitException";
    private static final String POOL_WAIT_TIMED_OUT = "PoolAcquireTimeoutException";

    private static final WireMockServer DOWNSTREAM = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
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
    @DisplayName("a downstream that does not answer fails at the response timeout (about 1 s for a 3 s delay), as ResourceAccessException")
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
    @DisplayName("a call within the limits answers")
    void callAnswers() {
        runner.withPropertyValues(pool(5, 10, "2s", "5s")).run(context -> {
            RestClient client = context.getBean(RestClient.Builder.class).baseUrl(DOWNSTREAM.baseUrl()).build();
            assertThat(call(client, "/quick")).isEqualTo("quick");
        });
    }

    @Test
    @DisplayName("max-connections 0 refuses to start: a pool that can never connect is a typo, not a setting")
    void zeroConnectionsRefusesToStart() {
        runner.withPropertyValues(pool(0, 10, "2s", "5s"))
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("a zero timeout refuses to start: Netty reads 0 as no timeout at all")
    void zeroTimeoutRefusesToStart() {
        runner.withPropertyValues(pool(5, 10, "0s", "5s"))
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("connect-timeout"));
        runner.withPropertyValues(pool(5, 10, "2s", "0s"))
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("response-timeout"));
    }
}
