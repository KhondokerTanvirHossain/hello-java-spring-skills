package {{root}}.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import {{root}}.core.filters.HeaderNames;
import {{root}}.core.security.CallerContextFilter;
import {{root}}.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What reaches the log files (GUIDE §7, decided: D17, D18), read from the files themselves: every
 * line of a request carries its trace ids, every line after authentication carries the caller,
 * under concurrency too, nothing is left for the next request, and a stack trace keeps its message.
 */
@DisplayName("Log context and content, read from the log files")
@Import({LogContextIntegrationTest.Routes.class, LogContextIntegrationTest.CallerContext.class})
class LogContextIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(LogContextIntegrationTest.class);
    private static final JsonMapper JSON = new JsonMapper();
    /** The log files outlive a run (a second run without a clean appends): markers are per run. */
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final String HOP = "/api/v1/test/kit-a/hop";

    @Value("${spring.application.name}")
    private String appName;

    /** A handler that logs one line, and one that fails with nothing to catch it. */
    @RestController
    static class Routes {

        @GetMapping(HOP)
        String hop(@RequestParam String marker) {
            log.info("hop marker={}", marker);
            return marker;
        }

        @GetMapping("/api/v1/test/kit-a/boom")
        String boom() {
            throw new IllegalStateException("boom-detail-" + RUN);
        }
    }

    /**
     * Puts {@link CallerContextFilter} after the security filter, as the service's security chain
     * does once it adds it after authentication.
     */
    @TestConfiguration
    static class CallerContext {

        @Bean
        FilterRegistrationBean<CallerContextFilter> callerContextFilter() {
            FilterRegistrationBean<CallerContextFilter> registration = new FilterRegistrationBean<>(new CallerContextFilter());
            registration.setOrder(Ordered.LOWEST_PRECEDENCE);
            return registration;
        }
    }

    private Path logFile(String name) {
        return Path.of(System.getProperty("LOG_DIR"), appName, name);
    }

    private List<JsonNode> jsonLines() throws Exception {
        return Files.readAllLines(logFile("app-json.log")).stream().map(JSON::readTree).toList();
    }

    private List<JsonNode> linesOf(String traceId) throws Exception {
        return jsonLines().stream().filter(line -> traceId.equals(line.path("Trace-Id").asString())).toList();
    }

    private List<JsonNode> hopLines(String marker) throws Exception {
        return jsonLines().stream()
                .filter(line -> ("hop marker=" + marker).equals(line.path("message").asString()))
                .toList();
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
    void everyLineCarriesTheTraceIdsAndTheCaller() throws Exception {
        String traceId = hop("user-a", null, "m-single-" + RUN);

        assertThat(traceId).as("the Trace-Id the service made and answered with").matches("[0-9a-f]{32}");
        List<JsonNode> lines = linesOf(traceId);
        assertThat(lines).as("request line, handler line and response line").hasSizeGreaterThanOrEqualTo(3);
        assertThat(lines).allSatisfy(line -> assertThat(line.path("traceId").asString()).isNotBlank());
        assertThat(lines.stream().map(line -> line.path("traceId").asString()).distinct()).as("one trace").hasSize(1);
        assertThat(hopLines("m-single-" + RUN)).singleElement().satisfies(line -> {
            assertThat(line.path("userId").asString()).isEqualTo("user-a");
            assertThat(line.path("Trace-Id").asString()).isEqualTo(traceId);
            assertThat(line.path("Method").asString()).isEqualTo("GET");
            assertThat(line.path("Uri").asString()).isEqualTo(HOP);
        });
    }

    @Test
    @DisplayName("20 concurrent callers never see each other's userId or Trace-Id")
    void concurrentRequestsKeepTheirOwnContext() throws Exception {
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
            assertThat(hopLines("m-par-" + RUN + "-" + i)).as("hop line of request %d", i).singleElement().satisfies(line -> {
                assertThat(line.path("userId").asString()).isEqualTo(expectedUser);
                assertThat(line.path("Trace-Id").asString()).isEqualTo(expectedTrace);
            });
        }
    }

    @Test
    @DisplayName("the next request, made without a token, logs no userId")
    void noUserIdLeaksToTheNextRequest() throws Exception {
        for (int i = 0; i < 10; i++) {
            hop("user-leak-" + i, "t-leak-" + RUN + "-" + i, "m-leak-" + RUN + "-" + i);
        }
        String anonymous = "t-anon-" + RUN;

        restTestClient.get().uri(HOP + "?marker=m-anon-" + RUN)
                .header(HeaderNames.TRACE_ID, anonymous)
                .exchange()
                .expectStatus().isUnauthorized();

        List<JsonNode> lines = linesOf(anonymous);
        assertThat(lines).as("request and response lines (an empty list would pass for the wrong reason)").hasSizeGreaterThanOrEqualTo(2);
        assertThat(lines).allSatisfy(line -> assertThat(line.path("userId").isMissingNode())
                .as("userId on %s", line.path("message").asString()).isTrue());
    }

    @Test
    @DisplayName("an unhandled error's stack trace keeps its class and its message, in both files (D17 amended 2026-11-24)")
    void stackTracesKeepTheirMessages() throws Exception {
        restTestClient.get().uri("/api/v1/test/kit-a/boom")
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a", "KIT-A"));
                    headers.set(HeaderNames.TRACE_ID, "t-boom-" + RUN);
                })
                .exchange()
                .expectStatus().isEqualTo(500);

        String expected = "java.lang.IllegalStateException: boom-detail-" + RUN;
        List<JsonNode> boomLines = linesOf("t-boom-" + RUN);
        assertThat(boomLines).as("this request's lines (an empty list would fail for the wrong reason)").isNotEmpty();
        assertThat(boomLines).anySatisfy(line ->
                assertThat(line.path("stack_trace").asString()).contains(expected));

        String errorLog = Files.readString(logFile("error.log"));
        assertThat(errorLog).contains(expected);
    }
}
