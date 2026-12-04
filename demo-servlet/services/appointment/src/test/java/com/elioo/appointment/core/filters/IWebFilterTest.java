package com.elioo.appointment.core.filters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;

/**
 * The request filter (GUIDE §7): one line per request, header names never values, paths it skips,
 * {@code Trace-Id} as the current W3C trace id and a client's id only logged (accepted: P42), and the
 * MDC keys it puts removed again when the request ends.
 */
@DisplayName("IWebFilter")
class IWebFilterTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-21T08:00:00Z"), ZoneOffset.UTC);
    /** The trace id of the current span, as tracing would have started it from the caller's traceparent. */
    private static final String T = "4bf92f3577b34da6a3ce929d0e0e4736";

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
        return new IWebFilter(CLOCK, new RequestLogProperties(enabled, skipPaths), tracerWithCurrentTrace(T));
    }

    /** A tracer whose current span belongs to trace traceId, or has no current span when traceId is null. */
    private static ObjectProvider<Tracer> tracerWithCurrentTrace(String traceId) {
        Tracer tracer = mock(Tracer.class);
        if (traceId != null) {
            Span span = mock(Span.class);
            TraceContext context = mock(TraceContext.class);
            when(context.traceId()).thenReturn(traceId);
            when(span.context()).thenReturn(context);
            when(tracer.currentSpan()).thenReturn(span);
        }
        return new StaticListableBeanFactory(Map.of("tracer", tracer)).getBeanProvider(Tracer.class);
    }

    private static Map<String, String> mdcDuringTheChain(MockHttpServletRequest request) throws Exception {
        Map<String, String> during = new HashMap<>();
        FilterChain chain = (req, res) -> during.putAll(MDC.getCopyOfContextMap());
        filter(true, List.of()).doFilter(request, new MockHttpServletResponse(), chain);
        return during;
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
    @DisplayName("answers with the current span's trace id as Trace-Id; with no current span or no tracer, a new 32-hex id")
    void traceIdHeaderIsTheW3cTraceId() throws Exception {
        RequestLogProperties properties = new RequestLogProperties(true, List.of());
        ObjectProvider<Tracer> noTracer = new StaticListableBeanFactory().getBeanProvider(Tracer.class);

        assertThat(run(filter(true, List.of()), new MockHttpServletRequest("GET", "/api/v1/things"))
                .getHeader(HeaderNames.TRACE_ID)).isEqualTo(T);
        assertThat(run(new IWebFilter(CLOCK, properties, tracerWithCurrentTrace(null)),
                new MockHttpServletRequest("GET", "/api/v1/things")).getHeader(HeaderNames.TRACE_ID)).matches("[0-9a-f]{32}");
        assertThat(run(new IWebFilter(CLOCK, properties, noTracer),
                new MockHttpServletRequest("GET", "/api/v1/things")).getHeader(HeaderNames.TRACE_ID)).matches("[0-9a-f]{32}");
    }

    @Test
    @DisplayName("puts a client-request-id in the MDC for the chain only, beside the trace's Trace-Id")
    void clientRequestIdIsPutForTheChainOnly() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/things");
        request.addHeader(HeaderNames.CLIENT_REQUEST_ID, "cr-1");

        assertThat(mdcDuringTheChain(request)).containsEntry(MDCKeys.CLIENT_REQUEST_ID, "cr-1")
                .containsEntry(MDCKeys.REQUEST_TRACE_ID, T);
        assertThat(MDC.get(MDCKeys.CLIENT_REQUEST_ID)).isNull();
    }

    @Test
    @DisplayName("a bare trace-id header is only a client id: logged as client-request-id, never the Trace-Id")
    void bareTraceIdHeaderIsOnlyAClientId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/things");
        request.addHeader(HeaderNames.TRACE_ID, "local-123");
        Map<String, String> during = new HashMap<>();
        FilterChain chain = (req, res) -> during.putAll(MDC.getCopyOfContextMap());
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter(true, List.of()).doFilter(request, response, chain);

        assertThat(during).containsEntry(MDCKeys.CLIENT_REQUEST_ID, "local-123")
                .doesNotContainEntry(MDCKeys.REQUEST_TRACE_ID, "local-123");
        assertThat(response.getHeader(HeaderNames.TRACE_ID)).isNotEqualTo("local-123").isEqualTo(T);
    }

    @Test
    @DisplayName("client-request-id wins over a bare trace-id")
    void clientRequestIdWinsOverTraceId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/things");
        request.addHeader(HeaderNames.CLIENT_REQUEST_ID, "cr-2");
        request.addHeader(HeaderNames.TRACE_ID, "local-456");

        assertThat(mdcDuringTheChain(request)).containsEntry(MDCKeys.CLIENT_REQUEST_ID, "cr-2");
    }

    @Test
    @DisplayName("a hostile client id is dropped, not replaced: no client-request-id in the MDC")
    void hostileClientIdsAreDropped() throws Exception {
        MockHttpServletRequest viaClientRequestId = new MockHttpServletRequest("GET", "/api/v1/things");
        viaClientRequestId.addHeader(HeaderNames.CLIENT_REQUEST_ID, "x\r\nforged");
        MockHttpServletRequest viaTraceId = new MockHttpServletRequest("GET", "/api/v1/things");
        viaTraceId.addHeader(HeaderNames.TRACE_ID, "x\r\nforged");

        assertThat(mdcDuringTheChain(viaClientRequestId)).doesNotContainKey(MDCKeys.CLIENT_REQUEST_ID);
        assertThat(mdcDuringTheChain(viaTraceId)).doesNotContainKey(MDCKeys.CLIENT_REQUEST_ID);
    }

    @Test
    @DisplayName("hands the chain the received-at time and adds no trace-id header")
    void chainSeesTheReceivedAtTime() throws Exception {
        Map<String, String> seen = new HashMap<>();
        FilterChain chain = (request, response) -> {
            HttpServletRequest http = (HttpServletRequest) request;
            seen.put(HeaderNames.TRACE_ID, http.getHeader(HeaderNames.TRACE_ID));
            seen.put(HeaderNames.REQUEST_RECEIVED_AT, http.getHeader(HeaderNames.REQUEST_RECEIVED_AT));
        };

        filter(true, List.of()).doFilter(new MockHttpServletRequest("GET", "/api/v1/things"), new MockHttpServletResponse(), chain);

        assertThat(seen.get(HeaderNames.REQUEST_RECEIVED_AT)).isEqualTo("2026-11-21T08:00:00Z");
        assertThat(seen.get(HeaderNames.TRACE_ID)).isNull();
    }

    @Test
    @DisplayName("puts Trace-Id, client-request-id, Method and Uri in the MDC for the chain and removes exactly those keys after it")
    void mdcKeysAreRemovedAfterTheRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/things");
        request.addHeader(HeaderNames.CLIENT_REQUEST_ID, "cr-mdc");
        Map<String, String> during = new HashMap<>();
        FilterChain chain = (req, res) -> during.putAll(MDC.getCopyOfContextMap());
        MDC.put(MDCKeys.TRACE_ID, "set-by-tracing");

        filter(true, List.of()).doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(during).containsEntry(MDCKeys.REQUEST_TRACE_ID, T)
                .containsEntry(MDCKeys.CLIENT_REQUEST_ID, "cr-mdc")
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

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/things");
        request.addHeader(HeaderNames.CLIENT_REQUEST_ID, "cr-throws");

        assertThatThrownBy(() -> filter(true, List.of()).doFilter(request, new MockHttpServletResponse(), chain))
                .isInstanceOf(IllegalStateException.class);

        assertThat(MDC.get(MDCKeys.REQUEST_TRACE_ID)).isNull();
        assertThat(MDC.get(MDCKeys.CLIENT_REQUEST_ID)).isNull();
        assertThat(MDC.get(MDCKeys.METHOD)).isNull();
        assertThat(MDC.get(MDCKeys.URI)).isNull();
        assertThat(logged.list).anySatisfy(event -> assertThat(event.getFormattedMessage()).startsWith("Response sent: "));
    }
}
