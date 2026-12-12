package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.SpringBootMockMvcBuilderCustomizer;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.integration.security.TestJwts;

import ch.qos.logback.classic.LoggerContext;
import io.micrometer.tracing.Baggage;
import io.micrometer.tracing.Tracer;
import tools.jackson.databind.JsonNode;

/**
 * What reaches the logs (GUIDE §7, decided: D17, D18; accepted: P42, P43), read from stdout, where the
 * service writes one JSON object per line: every line of a request carries its trace ids and the
 * service's resource, {@code Trace-Id} is the W3C trace id the caller's {@code traceparent}
 * continues and a client's own id is only logged, every line after authentication carries the
 * caller, under concurrency too, nothing is left for the next request, a stack trace keeps its
 * message, and a message with a newline stays one line.
 */
@DisplayName("Log context and content, read from stdout")
@ExtendWith(OutputCaptureExtension.class)
@Import(LogContextIntegrationTest.Routes.class)
class LogContextIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(LogContextIntegrationTest.class);
    /** The captured output spans the class's earlier tests too: markers keep each test to its own lines. */
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final String HOP = "/api/v1/test/kit-a/hop";
    private static final String W3C_TRACE_ID = "[0-9a-f]{32}";

    @Value("${spring.application.name}")
    private String appName;

    @Autowired
    private WebApplicationContext applicationContext;

    @Autowired
    private Tracer tracer;

    /**
     * A handler that logs one line, one that logs a message with quotes and a newline, and one
     * that fails with nothing to catch it.
     */
    @RestController
    static class Routes {

        @GetMapping(HOP)
        String hop(@RequestParam String marker) {
            log.info("hop marker={}", marker);
            return marker;
        }

        @GetMapping("/api/v1/test/kit-a/multi")
        String multi(@RequestParam String marker) {
            log.info("multi marker={} {}", marker, "\"quoted\"\nINFO forged line");
            return marker;
        }

        @GetMapping("/api/v1/test/kit-a/boom")
        String boom() {
            throw new IllegalStateException("boom-detail-" + RUN);
        }
    }

    /** Built once: Boot's customizer registers a bean in the context, and a second one would clash. */
    private static RestTestClient inProcessClient;

    /**
     * A client that hands requests to the service in-process, through the same servlet filters: each
     * request runs on the calling thread.
     */
    private RestTestClient inProcessClient() {
        if (inProcessClient == null) {
            DefaultMockMvcBuilder inProcess = MockMvcBuilders.webAppContextSetup(applicationContext);
            new SpringBootMockMvcBuilderCustomizer(applicationContext).customize(inProcess);
            inProcessClient = RestTestClient.bindTo(inProcess.build()).build();
        }
        return inProcessClient;
    }

    private static List<JsonNode> hopLines(CapturedOutput output, String marker) {
        return LogLines.withMessage(output, "hop marker=" + marker);
    }

    /** One authenticated hop that continues trace traceId (none when null); returns the Trace-Id the service answered with. */
    private String hop(String subject, String traceId, String marker) {
        return hop(subject, marker, headers -> {
            if (traceId != null) {
                headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
            }
        });
    }

    /** One authenticated hop with the caller's own headers; returns the Trace-Id the service answered with. */
    private String hop(String subject, String marker, Consumer<HttpHeaders> callerHeaders) {
        return restTestClient.get().uri(HOP + "?marker=" + marker)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token(subject, "KIT-A"));
                    callerHeaders.accept(headers);
                })
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseHeaders()
                .getFirst(HeaderNames.TRACE_ID);
    }

    @Test
    @DisplayName("every line of a request carries its traceId and Trace-Id, the Trace-Id header is the logged one, and the handler's line carries userId")
    void everyLineCarriesTheTraceIdsAndTheCaller(CapturedOutput output) {
        String traceId = hop("user-a", null, "m-single-" + RUN);

        assertThat(traceId).as("the Trace-Id the service made and answered with").matches("[0-9a-f]{32}");
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request line, handler line and response line").hasSizeGreaterThanOrEqualTo(3);
        assertThat(lines).allSatisfy(line -> assertThat(line.path("traceId").asString()).isEqualTo(traceId));
        assertThat(hopLines(output, "m-single-" + RUN)).singleElement().satisfies(line -> {
            assertThat(line.path("userId").asString()).isEqualTo("user-a");
            assertThat(line.path("Trace-Id").asString()).isEqualTo(traceId);
            assertThat(line.path("Method").asString()).isEqualTo("GET");
            assertThat(line.path("Uri").asString()).isEqualTo(HOP);
        });
    }

    @Test
    @DisplayName("every line of a request carries service.name, service.version and deployment.environment")
    void everyLineCarriesTheResource(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        hop("user-a", traceId, "m-resource-" + RUN);

        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        // Logback is configured once per JVM, by the context that started last. In a test run that can be
        // another test's (the telemetry test sets its own version), so the lines are held to what Logback
        // holds; in a deployed service, with one context, that is this service's resource.
        LoggerContext logback = (LoggerContext) LoggerFactory.getILoggerFactory();
        assertThat(lines).allSatisfy(line -> {
            assertThat(line.path("service.name").asString()).isEqualTo(appName);
            assertThat(line.path("service.version").asString()).isNotBlank()
                    .isEqualTo(logback.getProperty("serviceVersion"));
            assertThat(line.path("deployment.environment").asString()).isNotBlank()
                    .isEqualTo(logback.getProperty("environment"));
        });
    }

    @Test
    @DisplayName("20 concurrent callers never see each other's userId or Trace-Id")
    void concurrentRequestsKeepTheirOwnContext(CapturedOutput output) throws Exception {
        List<String> traceIds = IntStream.range(0, 20).mapToObj(i -> TestTraceparents.newTraceId()).toList();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> calls = IntStream.range(0, 20)
                    .mapToObj(i -> callers.submit(() -> hop("user-" + i, traceIds.get(i), "m-par-" + RUN + "-" + i)))
                    .toList();
            for (Future<String> call : calls) {
                call.get();
            }
        }

        for (int i : IntStream.range(0, 20).toArray()) {
            String expectedUser = "user-" + i;
            String expectedTrace = traceIds.get(i);
            assertThat(hopLines(output, "m-par-" + RUN + "-" + i)).as("hop line of request %d", i).singleElement().satisfies(line -> {
                assertThat(line.path("userId").asString()).isEqualTo(expectedUser);
                assertThat(line.path("Trace-Id").asString()).isEqualTo(expectedTrace);
            });
        }
    }

    @Test
    @DisplayName("the next request, made without a token, logs no userId")
    void noUserIdLeaksToTheNextRequest(CapturedOutput output) {
        for (int i = 0; i < 10; i++) {
            hop("user-leak-" + i, TestTraceparents.newTraceId(), "m-leak-" + RUN + "-" + i);
        }
        String anonymous = TestTraceparents.newTraceId();

        restTestClient.get().uri(HOP + "?marker=m-anon-" + RUN)
                .header(HeaderNames.TRACEPARENT, TestTraceparents.header(anonymous, true))
                .exchange()
                .expectStatus().isUnauthorized();

        List<JsonNode> lines = LogLines.withTraceId(output, anonymous);
        assertThat(lines).as("request and response lines (an empty list would pass for the wrong reason)").hasSizeGreaterThanOrEqualTo(2);
        assertThat(lines).allSatisfy(line -> assertThat(line.path("userId").isMissingNode())
                .as("userId on %s", line.path("message").asString()).isTrue());
    }

    @Test
    @DisplayName("an unhandled error's stack trace keeps its class and its message (D17 amended 2026-11-24)")
    void stackTracesKeepTheirMessages(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        restTestClient.get().uri("/api/v1/test/kit-a/boom")
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                })
                .exchange()
                .expectStatus().isEqualTo(500);

        List<JsonNode> boomLines = LogLines.withTraceId(output, traceId);
        assertThat(boomLines).as("this request's lines (an empty list would fail for the wrong reason)").isNotEmpty();
        assertThat(boomLines).anySatisfy(line -> assertThat(line.path("stack_trace").asString())
                .contains("java.lang.IllegalStateException: boom-detail-" + RUN));
    }

    @Test
    @DisplayName("a message with quotes and a newline stays one JSON line; no forged line reaches stdout")
    void aMultiLineMessageStaysOneJsonLine(CapturedOutput output) {
        String marker = "m-multi-" + RUN;
        restTestClient.get().uri("/api/v1/test/kit-a/multi?marker=" + marker)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isOk();

        assertThat(LogLines.withMessage(output, "multi marker=" + marker + " \"quoted\"\nINFO forged line"))
                .singleElement()
                .satisfies(line -> assertThat(line.path("message").asString()).contains("\n"));
        assertThat(output.getOut().lines()).noneMatch(line -> line.startsWith("INFO forged line"));
    }

    @Test
    @DisplayName("a caller's traceparent is continued: the Trace-Id header, the handler's traceId and its Trace-Id are its trace id (P42)")
    void traceparentContinuesTheTrace(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();

        assertThat(hop("user-a", traceId, "m-continue-" + RUN)).isEqualTo(traceId);

        assertThat(hopLines(output, "m-continue-" + RUN)).singleElement().satisfies(line -> {
            assertThat(line.path("traceId").asString()).isEqualTo(traceId);
            assertThat(line.path("Trace-Id").asString()).isEqualTo(traceId);
        });
    }

    @Test
    @DisplayName("an unsampled parent (flags 00) keeps its trace id: in the Trace-Id header and on every line (P42)")
    void unsampledParentKeepsItsTraceId(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();

        String answered = hop("user-a", "m-unsampled-" + RUN,
                headers -> headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, false)));

        assertThat(answered).isEqualTo(traceId);
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        assertThat(lines).allSatisfy(line -> assertThat(line.path("traceId").asString()).isEqualTo(traceId));
    }

    @Test
    @DisplayName("a hostile traceparent starts a fresh trace: the request answers, Trace-Id is new and valid, no forged line (P42)")
    void hostileTraceparentStartsAFreshTrace(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        List<String> overTheWire = List.of(
                "00-zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz-00f067aa0ba902b7-01",
                "00-" + traceId.substring(1) + "-00f067aa0ba902b7-01");
        for (String traceparent : overTheWire) {
            assertThat(hop("user-a", "m-hostile-" + RUN, headers -> headers.set(HeaderNames.TRACEPARENT, traceparent)))
                    .as("Trace-Id for %s", traceparent).matches(W3C_TRACE_ID);
        }

        // No HTTP client puts CR/LF in a header value on the wire (the client refuses it), so this one
        // is handed to the service in-process, through the same servlet filters, where the value
        // arrives exactly as written.
        // The forged line is this run's own: the class's earlier lines (a message with a newline) hold
        // "INFO forged" on purpose, and the captured output spans them.
        String forgedLine = "INFO forged-crlf-" + RUN;
        String forged = "00-" + traceId + "-00f067aa0ba902b7-01\r\n" + forgedLine;
        String answered = inProcessClient()
                .get().uri(HOP + "?marker=m-hostile-crlf-" + RUN)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, forged);
                })
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseHeaders()
                .getFirst(HeaderNames.TRACE_ID);

        assertThat(answered).matches(W3C_TRACE_ID).isNotEqualTo(traceId);
        // Nothing hostile reaches the output: not as a line of its own, nor inside a JSON line.
        assertThat(output.getOut().lines()).noneMatch(line -> line.contains(forgedLine));
        for (String traceparent : overTheWire) {
            assertThat(output.getOut()).as("the output").doesNotContain(traceparent);
        }
    }

    @Test
    @DisplayName("a client-request-id is on every line of the request and is never the Trace-Id (P42)")
    void clientRequestIdIsLoggedNeverTheTrace(CapturedOutput output) {
        String clientId = "cr-" + RUN;

        String traceId = hop("user-a", "m-client-" + RUN, headers -> headers.set(HeaderNames.CLIENT_REQUEST_ID, clientId));

        assertThat(traceId).matches(W3C_TRACE_ID);
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        assertThat(lines).allSatisfy(line -> assertThat(line.path("client-request-id").asString()).isEqualTo(clientId));
        assertThat(LogLines.json(output)).filteredOn(line -> clientId.equals(line.path("client-request-id").asString()))
                .isNotEmpty()
                .allSatisfy(line -> assertThat(line.path("Trace-Id").asString()).isNotEqualTo(clientId));
    }

    @Test
    @DisplayName("B3 headers do not continue a trace: propagation is W3C only (P42)")
    void b3HeadersDoNotContinueATrace() {
        String traceId = TestTraceparents.newTraceId();

        String answered = hop("user-a", "m-b3-" + RUN, headers -> {
            headers.set("X-B3-TraceId", traceId);
            headers.set("X-B3-SpanId", "00f067aa0ba902b7");
        });

        assertThat(answered).matches(W3C_TRACE_ID).isNotEqualTo(traceId);
    }

    @Test
    @DisplayName("a request leaves no span, baggage or userId on its thread: a pooled thread's next request starts clean (P42)")
    void aRequestLeavesNothingOnItsThread() throws Exception {
        RestTestClient inProcess = inProcessClient();
        // A thread of its own: the test worker's thread may hold what an earlier test left there.
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            worker.submit(() -> {
                assertThat(tracer.currentSpan()).as("a span before the request").isNull();
                inProcess.get().uri(HOP + "?marker=m-thread-" + RUN)
                        .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                        .exchange()
                        .expectStatus().isOk();

                assertThat(tracer.currentSpan()).as("a span left on the thread").isNull();
                Baggage userId = tracer.getBaggage(MDCKeys.USER_ID);
                assertThat(userId == null ? null : userId.get()).as("userId baggage left on the thread").isNull();
                assertThat(MDC.get(MDCKeys.USER_ID)).as("userId left in the MDC").isNull();
                return null;
            }).get();
        }
    }
}
