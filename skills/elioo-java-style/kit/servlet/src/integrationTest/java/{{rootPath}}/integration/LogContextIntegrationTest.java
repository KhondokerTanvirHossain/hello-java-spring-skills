package {{root}}.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import {{root}}.core.filters.HeaderNames;
import {{root}}.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;

/**
 * What reaches the logs (GUIDE §7, decided: D17, D18; accepted: P43), read from stdout, where the
 * service writes one JSON object per line: every line of a request carries its trace ids and the
 * service's resource, every line after authentication carries the caller, under concurrency too,
 * nothing is left for the next request, a stack trace keeps its message, and a message with a
 * newline stays one line.
 */
@DisplayName("Log context and content, read from stdout")
@ExtendWith(OutputCaptureExtension.class)
@Import(LogContextIntegrationTest.Routes.class)
class LogContextIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(LogContextIntegrationTest.class);
    /** The captured output spans the class's earlier tests too: markers keep each test to its own lines. */
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final String HOP = "/api/v1/test/kit-a/hop";

    @Value("${spring.application.name}")
    private String appName;

    @Value("${management.opentelemetry.resource-attributes.service.version}")
    private String serviceVersion;

    @Value("${management.opentelemetry.resource-attributes.deployment.environment}")
    private String environment;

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

    private static List<JsonNode> hopLines(CapturedOutput output, String marker) {
        return LogLines.withMessage(output, "hop marker=" + marker);
    }

    /** One authenticated hop; returns the trace id the service answered with. */
    private String hop(String subject, String traceId, String marker) {
        return restTestClient.get().uri(HOP + "?marker=" + marker)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token(subject, "KIT-A"));
                    if (traceId != null) {
                        headers.set(HeaderNames.TRACE_ID, traceId);
                    }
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
        assertThat(lines).allSatisfy(line -> assertThat(line.path("traceId").asString()).isNotBlank());
        assertThat(lines.stream().map(line -> line.path("traceId").asString()).distinct()).as("one trace").hasSize(1);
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
        hop("user-a", "t-resource-" + RUN, "m-resource-" + RUN);

        List<JsonNode> lines = LogLines.withTraceId(output, "t-resource-" + RUN);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        assertThat(lines).allSatisfy(line -> {
            assertThat(line.path("service.name").asString()).isEqualTo(appName);
            assertThat(line.path("service.version").asString()).isEqualTo(serviceVersion);
            assertThat(line.path("deployment.environment").asString()).isEqualTo(environment);
        });
    }

    @Test
    @DisplayName("20 concurrent callers never see each other's userId or Trace-Id")
    void concurrentRequestsKeepTheirOwnContext(CapturedOutput output) throws Exception {
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> calls = IntStream.range(0, 20)
                    .mapToObj(i -> callers.submit(() -> hop("user-" + i, "t-" + RUN + "-" + i, "m-par-" + RUN + "-" + i)))
                    .toList();
            for (Future<String> call : calls) {
                call.get();
            }
        }

        for (int i : IntStream.range(0, 20).toArray()) {
            String expectedUser = "user-" + i;
            String expectedTrace = "t-" + RUN + "-" + i;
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
            hop("user-leak-" + i, "t-leak-" + RUN + "-" + i, "m-leak-" + RUN + "-" + i);
        }
        String anonymous = "t-anon-" + RUN;

        restTestClient.get().uri(HOP + "?marker=m-anon-" + RUN)
                .header(HeaderNames.TRACE_ID, anonymous)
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
        restTestClient.get().uri("/api/v1/test/kit-a/boom")
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a", "KIT-A"));
                    headers.set(HeaderNames.TRACE_ID, "t-boom-" + RUN);
                })
                .exchange()
                .expectStatus().isEqualTo(500);

        List<JsonNode> boomLines = LogLines.withTraceId(output, "t-boom-" + RUN);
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
}
