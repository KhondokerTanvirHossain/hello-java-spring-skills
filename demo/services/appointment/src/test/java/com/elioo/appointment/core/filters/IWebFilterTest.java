package com.elioo.appointment.core.filters;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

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

/** The request filter (GUIDE §7): one line per request, header names never values, paths it skips. */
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

    @Test
    @DisplayName("returns the client's safe trace id, or a new one for a hostile value")
    void traceIdHeader() {
        MockServerWebExchange safe = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/things")
                .header(HeaderNames.TRACE_ID, "local-123").build());
        MockServerWebExchange hostile = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/things")
                .header(HeaderNames.TRACE_ID, "x\r\nforged").build());
        IWebFilter filter = filter(true, List.of());

        StepVerifier.create(filter.filter(safe, DONE)).verifyComplete();
        StepVerifier.create(filter.filter(hostile, DONE)).verifyComplete();

        assertThat(safe.getResponse().getHeaders().getFirst(HeaderNames.TRACE_ID)).isEqualTo("local-123");
        assertThat(hostile.getResponse().getHeaders().getFirst(HeaderNames.TRACE_ID)).matches("[0-9a-f]{32}");
    }
}
