package com.elioo.appointment.core.filters;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.context.ContextView;

/**
 * The request filter (GUIDE §7): one line per request, header names never values, paths it skips,
 * {@code Trace-Id} a W3C trace id and a client's id only logged (accepted: P42). Here no observation
 * runs, so {@code Trace-Id} is new; LogContextIntegrationTest proves it continues the caller's trace.
 */
@DisplayName("IWebFilter")
class IWebFilterTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-21T08:00:00Z"), ZoneOffset.UTC);
    private static final WebFilterChain DONE = exchange -> Mono.empty();

    private final Logger filterLog = (Logger) LoggerFactory.getLogger(IWebFilter.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void capture() {
        logged.start();
        filterLog.addAppender(logged);
    }

    @AfterEach
    void release() {
        filterLog.detachAppender(logged);
    }

    private static IWebFilter filter(boolean enabled, List<String> skipPaths) {
        return new IWebFilter(CLOCK, new RequestLogProperties(enabled, skipPaths));
    }

    private void run(IWebFilter filter, MockServerHttpRequest request) {
        StepVerifier.create(filter.filter(MockServerWebExchange.from(request), DONE)).verifyComplete();
    }

    @Test
    @DisplayName("logs a request with its header names and never their values")
    void logsHeaderNamesNeverValues() {
        run(filter(true, List.of("/actuator")), MockServerHttpRequest.get("/api/v1/things")
                .header("Authorization", "Bearer secret-token-value").build());

        assertThat(logged.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("Request received: GET /api/v1/things").containsIgnoringCase("authorization"));
        assertThat(logged.list).allSatisfy(event ->
                assertThat(event.getFormattedMessage()).doesNotContain("secret-token-value"));
    }

    @Test
    @DisplayName("does not log a path under a skip path")
    void skipPathsAreNotLogged() {
        run(filter(true, List.of("/actuator")), MockServerHttpRequest.get("/actuator/health").build());

        assertThat(logged.list).isEmpty();
    }

    @Test
    @DisplayName("logs nothing when request logging is off")
    void disabledLogsNothing() {
        run(filter(false, List.of()), MockServerHttpRequest.get("/api/v1/things").build());

        assertThat(logged.list).isEmpty();
    }

    /** The Reactor context the chain runs with. */
    private static ContextView contextSeenByTheChain(MockServerHttpRequest request) {
        AtomicReference<ContextView> seen = new AtomicReference<>();
        WebFilterChain chain = exchange -> Mono.deferContextual(context -> {
            seen.set(context);
            return Mono.empty();
        });
        StepVerifier.create(filter(true, List.of()).filter(MockServerWebExchange.from(request), chain)).verifyComplete();
        return seen.get();
    }

    @Test
    @DisplayName("with no trace running, Trace-Id is a new 32-hex id")
    void traceIdHeaderIsNewWithoutATrace() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/things").build());

        StepVerifier.create(filter(true, List.of()).filter(exchange, DONE)).verifyComplete();

        assertThat(exchange.getResponse().getHeaders().getFirst(HeaderNames.TRACE_ID)).matches("[0-9a-f]{32}");
    }

    @Test
    @DisplayName("a bare trace-id header is only a client id: in the context as client-request-id, never the Trace-Id")
    void bareTraceIdHeaderIsOnlyAClientId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/things")
                .header(HeaderNames.TRACE_ID, "local-123").build());
        AtomicReference<ContextView> seen = new AtomicReference<>();
        WebFilterChain chain = traced -> Mono.deferContextual(context -> {
            seen.set(context);
            return Mono.empty();
        });

        StepVerifier.create(filter(true, List.of()).filter(exchange, chain)).verifyComplete();

        assertThat(seen.get().<String>get(MDCKeys.CLIENT_REQUEST_ID)).isEqualTo("local-123");
        assertThat(seen.get().<String>get(MDCKeys.REQUEST_TRACE_ID)).isNotEqualTo("local-123").matches("[0-9a-f]{32}");
        assertThat(exchange.getResponse().getHeaders().getFirst(HeaderNames.TRACE_ID)).isNotEqualTo("local-123");
    }

    @Test
    @DisplayName("client-request-id wins over a bare trace-id")
    void clientRequestIdWinsOverTraceId() {
        ContextView context = contextSeenByTheChain(MockServerHttpRequest.get("/api/v1/things")
                .header(HeaderNames.CLIENT_REQUEST_ID, "cr-2").header(HeaderNames.TRACE_ID, "local-456").build());

        assertThat(context.<String>get(MDCKeys.CLIENT_REQUEST_ID)).isEqualTo("cr-2");
    }

    @Test
    @DisplayName("a hostile client id is dropped, not replaced: no client-request-id in the context")
    void hostileClientIdsAreDropped() {
        assertThat(contextSeenByTheChain(MockServerHttpRequest.get("/api/v1/things")
                .header(HeaderNames.CLIENT_REQUEST_ID, "x\r\nforged").build()).hasKey(MDCKeys.CLIENT_REQUEST_ID)).isFalse();
        assertThat(contextSeenByTheChain(MockServerHttpRequest.get("/api/v1/things")
                .header(HeaderNames.TRACE_ID, "x\r\nforged").build()).hasKey(MDCKeys.CLIENT_REQUEST_ID)).isFalse();
    }

    @Test
    @DisplayName("hands the chain the received-at time and adds no trace-id header")
    void chainSeesTheReceivedAtTime() {
        AtomicReference<SeenHeaders> seen = new AtomicReference<>();
        WebFilterChain chain = traced -> {
            seen.set(new SeenHeaders(traced.getRequest().getHeaders().getFirst(HeaderNames.TRACE_ID),
                    traced.getRequest().getHeaders().getFirst(HeaderNames.REQUEST_RECEIVED_AT)));
            return Mono.empty();
        };

        StepVerifier.create(filter(true, List.of())
                .filter(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/things").build()), chain)).verifyComplete();

        assertThat(seen.get().receivedAt()).isEqualTo("2026-11-21T08:00:00Z");
        assertThat(seen.get().traceId()).isNull();
    }

    /** The two headers the chain saw. */
    private record SeenHeaders(String traceId, String receivedAt) {
    }
}
