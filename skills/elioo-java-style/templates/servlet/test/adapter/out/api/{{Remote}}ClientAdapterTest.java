package {{root}}.{{feature}}.adapter.out.api;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;

import {{root}}.core.config.HttpClientConfig;
import {{root}}.core.filters.MDCKeys;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.out.api.client.{{Remote}}Client;
import {{root}}.{{feature}}.adapter.out.api.dto.{{Remote}}{{Feature}}Dto;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * The adapter against a WireMock {{Remote}} (GUIDE §9, §11, accepted: P6), through the kit's
 * {@code RestClient.Builder} on Reactor Netty: the adapter's own timeout bounds the whole call, an
 * open circuit refuses without calling, and every failure is {@code DOWNSTREAM_UNAVAILABLE},
 * logged once at ERROR with its exception.
 *
 * <p>The client here is a minimal {@link {{Remote}}Client} over the kit's builder: what is under
 * test is the adapter's timeout and breaker, not the slice's wire format.
 */
@DisplayName("{{Remote}}ClientAdapter")
class {{Remote}}ClientAdapterTest {

    private static final String PATH = "/{{resource}}";
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final WireMockServer REMOTE =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    /** The kit's pool, with a response timeout (the gap between reads) longer than the adapter's whole-call timeout. */
    private final ApplicationContextRunner httpClient = new ApplicationContextRunner()
            .withUserConfiguration(HttpClientConfig.class)
            .withPropertyValues(
                    "elioo.http-client.max-connections=5",
                    "elioo.http-client.pending-acquire-max-count=10",
                    "elioo.http-client.connect-timeout=2s",
                    "elioo.http-client.response-timeout=3s");

    private final Logger adapterLog = (Logger) LoggerFactory.getLogger({{Remote}}ClientAdapter.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeAll
    static void start() {
        REMOTE.start();
    }

    @AfterAll
    static void stop() {
        REMOTE.stop();
    }

    @BeforeEach
    void captureAdapterLog() {
        REMOTE.resetAll();
        logged.start();
        adapterLog.addAppender(logged);
    }

    @AfterEach
    void releaseAdapterLog() {
        adapterLog.detachAppender(logged);
    }

    /** An adapter over a client on the kit's builder, with a breaker that opens after two failed calls. */
    private void withAdapter(Consumer<{{Remote}}ClientAdapter> test) {
        withAdapter(httpClient, test);
    }

    private void withAdapter(ApplicationContextRunner pool, Consumer<{{Remote}}ClientAdapter> test) {
        pool.run(context -> {
            RestClient restClient = context.getBean(RestClient.Builder.class).baseUrl(REMOTE.baseUrl()).build();
            {{Remote}}Client client = ({{ownerCamel}}Id, since) -> restClient.get().uri(PATH)
                    .retrieve()
                    .body(new ParameterizedTypeReference<List<{{Remote}}{{Feature}}Dto>>() { });
            CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                    .slidingWindowSize(2)
                    .minimumNumberOfCalls(2)
                    .failureRateThreshold(50)
                    .waitDurationInOpenState(Duration.ofMinutes(1))
                    .build());
            test.accept(new {{Remote}}ClientAdapter(client, breakers, TIMEOUT));
        });
    }

    private static ErrorCode codeOf(Throwable e) {
        return ((AppException) e).getErrorCode();
    }

    private List<ILoggingEvent> errors() {
        return logged.list.stream().filter(event -> event.getLevel() == Level.ERROR).toList();
    }

    @Test
    @DisplayName("a call within the timeout answers the remote's records")
    void answers() {
        REMOTE.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("[]")));

        withAdapter(adapter -> assertThat(adapter.fetchSince("owner-1", Instant.EPOCH)).isEmpty());

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("the call runs on its own thread with the request's log context (GUIDE §7)")
    void callCarriesTheLogContext() {
        AtomicReference<String> seen = new AtomicReference<>();
        {{Remote}}Client client = ({{ownerCamel}}Id, since) -> {
            seen.set(MDC.get(MDCKeys.USER_ID));
            return List.of();
        };
        MDC.put(MDCKeys.USER_ID, "user-a");
        try {
            new {{Remote}}ClientAdapter(client, CircuitBreakerRegistry.ofDefaults(), TIMEOUT).fetchSince("owner-1", Instant.EPOCH);
        } finally {
            MDC.remove(MDCKeys.USER_ID);
        }

        assertThat(seen).hasValue("user-a");
    }

    @Test
    @DisplayName("a reply that trickles in past the adapter's timeout fails at the timeout, though no gap reaches the response timeout")
    void wholeCallIsBounded() {
        REMOTE.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("[]")
                .withChunkedDribbleDelay(2, 4000)));

        withAdapter(adapter -> {
            long start = System.nanoTime();
            assertThatThrownBy(() -> adapter.fetchSince("owner-1", Instant.EPOCH))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            assertThat(waited).isGreaterThanOrEqualTo(TIMEOUT.minusMillis(100)).isLessThan(Duration.ofMillis(2500));
        });

        assertThat(errors()).as("one ERROR line, with the exception").singleElement()
                .satisfies(event -> assertThat(event.getThrowableProxy()).isNotNull());
    }

    @Test
    @DisplayName("a call cut off at the timeout gives its connection back: with a pool of one, the next call answers")
    void timedOutCallReleasesItsConnection() {
        REMOTE.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("[]")
                .withChunkedDribbleDelay(2, 4000)));

        withAdapter(httpClient.withPropertyValues("elioo.http-client.max-connections=1"), adapter -> {
            assertThatThrownBy(() -> adapter.fetchSince("owner-1", Instant.EPOCH)).isInstanceOf(AppException.class);

            // The trickling reply would hold the one connection for 3 s more, past the 2 s a queued
            // call waits for it: only a released connection lets this call answer.
            REMOTE.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse()
                    .withHeader("Content-Type", "application/json").withBody("[]")));
            assertThat(adapter.fetchSince("owner-1", Instant.EPOCH)).isEmpty();
        });
    }

    @Test
    @DisplayName("an error status from the remote is DOWNSTREAM_UNAVAILABLE, logged once with its exception")
    void errorStatusIsDownstreamUnavailable() {
        REMOTE.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(503)));

        withAdapter(adapter -> assertThatThrownBy(() -> adapter.fetchSince("owner-1", Instant.EPOCH))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE)));

        assertThat(errors()).singleElement().satisfies(event -> assertThat(event.getThrowableProxy()).isNotNull());
    }

    @Test
    @DisplayName("an error body never reaches a log line: it may carry personal or health data (P30, F14)")
    void errorBodyIsNotLogged() {
        String marker = "body-marker-patient-diagnosis";
        REMOTE.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(422)
                .withHeader("Content-Type", "application/json").withBody("{\"detail\":\"" + marker + "\"}")));
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> everything = new ListAppender<>();
        everything.start();
        root.addAppender(everything);
        try {
            withAdapter(adapter -> assertThatThrownBy(() -> adapter.fetchSince("owner-1", Instant.EPOCH))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE)));
        } finally {
            root.detachAppender(everything);
        }

        assertThat(errors()).as("the failure is still logged once, with its exception").singleElement()
                .satisfies(event -> assertThat(event.getThrowableProxy()).isNotNull());
        assertThat(everything.list).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(marker);
            if (event.getThrowableProxy() != null) {
                assertThat(ThrowableProxyUtil.asString(event.getThrowableProxy())).doesNotContain(marker);
            }
        });
    }

    @Test
    @DisplayName("after failed calls the circuit opens: the next call is DOWNSTREAM_UNAVAILABLE at once and never reaches the remote")
    void openCircuitRefusesWithoutCalling() {
        REMOTE.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(503)));

        withAdapter(adapter -> {
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> adapter.fetchSince("owner-1", Instant.EPOCH)).isInstanceOf(AppException.class);
            }

            long start = System.nanoTime();
            assertThatThrownBy(() -> adapter.fetchSince("owner-1", Instant.EPOCH))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
        });

        REMOTE.verify(2, getRequestedFor(urlPathEqualTo(PATH)));
    }
}
