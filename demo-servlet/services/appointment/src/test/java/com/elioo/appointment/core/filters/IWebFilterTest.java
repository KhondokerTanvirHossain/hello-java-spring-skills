package com.elioo.appointment.core.filters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The request filter (GUIDE §7): one line per request, header names never values, paths it skips,
 * and the MDC keys it puts removed again when the request ends.
 */
@DisplayName("IWebFilter")
class IWebFilterTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-21T08:00:00Z"), ZoneOffset.UTC);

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
        MDC.clear();
    }

    private static IWebFilter filter(boolean enabled, List<String> skipPaths) {
        return new IWebFilter(CLOCK, new RequestLogProperties(enabled, skipPaths));
    }

    private static MockHttpServletResponse run(IWebFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    @DisplayName("logs a request with its header names and never their values")
    void logsHeaderNamesNeverValues() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/things");
        request.addHeader("Authorization", "Bearer secret-token-value");

        run(filter(true, List.of("/actuator")), request);

        assertThat(logged.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("Request received: GET /api/v1/things").containsIgnoringCase("authorization"));
        assertThat(logged.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .startsWith("Response sent: 200 OK in "));
        assertThat(logged.list).allSatisfy(event ->
                assertThat(event.getFormattedMessage()).doesNotContain("secret-token-value"));
    }

    @Test
    @DisplayName("does not log a path under a skip path")
    void skipPathsAreNotLogged() throws Exception {
        run(filter(true, List.of("/actuator")), new MockHttpServletRequest("GET", "/actuator/health"));

        assertThat(logged.list).isEmpty();
    }

    @Test
    @DisplayName("logs nothing when request logging is off")
    void disabledLogsNothing() throws Exception {
        run(filter(false, List.of()), new MockHttpServletRequest("GET", "/api/v1/things"));

        assertThat(logged.list).isEmpty();
    }

    @Test
    @DisplayName("returns the client's safe trace id, or a new one for a hostile value")
    void traceIdHeader() throws Exception {
        MockHttpServletRequest safe = new MockHttpServletRequest("GET", "/api/v1/things");
        safe.addHeader(HeaderNames.TRACE_ID, "local-123");
        MockHttpServletRequest hostile = new MockHttpServletRequest("GET", "/api/v1/things");
        hostile.addHeader(HeaderNames.TRACE_ID, "x\r\nforged");
        IWebFilter filter = filter(true, List.of());

        assertThat(run(filter, safe).getHeader(HeaderNames.TRACE_ID)).isEqualTo("local-123");
        assertThat(run(filter, hostile).getHeader(HeaderNames.TRACE_ID)).matches("[0-9a-f]{32}");
    }

    @Test
    @DisplayName("hands the chain the accepted trace id and the received-at time, never the hostile value")
    void chainSeesTheAcceptedTraceId() throws Exception {
        MockHttpServletRequest hostile = new MockHttpServletRequest("GET", "/api/v1/things");
        hostile.addHeader(HeaderNames.TRACE_ID, "x\r\nforged");
        Map<String, String> seen = new HashMap<>();
        FilterChain chain = (request, response) -> {
            HttpServletRequest http = (HttpServletRequest) request;
            seen.put(HeaderNames.TRACE_ID, http.getHeader(HeaderNames.TRACE_ID));
            seen.put(HeaderNames.REQUEST_RECEIVED_AT, http.getHeader(HeaderNames.REQUEST_RECEIVED_AT));
        };

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(true, List.of()).doFilter(hostile, response, chain);

        assertThat(seen.get(HeaderNames.TRACE_ID)).isEqualTo(response.getHeader(HeaderNames.TRACE_ID));
        assertThat(seen.get(HeaderNames.REQUEST_RECEIVED_AT)).isEqualTo("2026-11-21T08:00:00Z");
    }

    @Test
    @DisplayName("puts Trace-Id, Method and Uri in the MDC for the chain and removes exactly those keys after it")
    void mdcKeysAreRemovedAfterTheRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/things");
        request.addHeader(HeaderNames.TRACE_ID, "t-mdc");
        Map<String, String> during = new HashMap<>();
        FilterChain chain = (req, res) -> during.putAll(MDC.getCopyOfContextMap());
        MDC.put(MDCKeys.TRACE_ID, "set-by-tracing");

        filter(true, List.of()).doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(during).containsEntry(MDCKeys.REQUEST_TRACE_ID, "t-mdc")
                .containsEntry(MDCKeys.METHOD, "POST")
                .containsEntry(MDCKeys.URI, "/api/v1/things");
        assertThat(MDC.getCopyOfContextMap()).as("only the keys the filter put are gone")
                .containsExactlyEntriesOf(Map.of(MDCKeys.TRACE_ID, "set-by-tracing"));
    }

    @Test
    @DisplayName("removes its MDC keys and still logs the response line when the chain throws")
    void mdcKeysAreRemovedWhenTheChainThrows() {
        FilterChain chain = (req, res) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> filter(true, List.of())
                .doFilter(new MockHttpServletRequest("GET", "/api/v1/things"), new MockHttpServletResponse(), chain))
                .isInstanceOf(IllegalStateException.class);

        assertThat(MDC.get(MDCKeys.REQUEST_TRACE_ID)).isNull();
        assertThat(MDC.get(MDCKeys.METHOD)).isNull();
        assertThat(MDC.get(MDCKeys.URI)).isNull();
        assertThat(logged.list).anySatisfy(event -> assertThat(event.getFormattedMessage()).startsWith("Response sent: "));
    }
}
