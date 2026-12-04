package {{root}}.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import {{root}}.core.filters.HeaderNames;
import {{root}}.integration.security.TestJwts;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

/**
 * What reaches the logs (GUIDE §7, decided: D17, D18; accepted: P43), read from stdout, where the
 * service writes one JSON object per line: every line after authentication carries the caller and
 * the trace ids, on every thread and under concurrency; every line carries the service's resource;
 * a stack trace keeps its message; a message with a newline stays one line.
 */
@DisplayName("Log context and content, read from stdout")
@ExtendWith(OutputCaptureExtension.class)
@Import(LogContextIntegrationTest.Routes.class)
class LogContextIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(LogContextIntegrationTest.class);
    /** The captured output spans the class's earlier tests too: markers keep each test to its own lines. */
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);

    @Value("${spring.application.name}")
    private String appName;

    @Value("${management.opentelemetry.resource-attributes.service.version}")
    private String serviceVersion;

    @Value("${management.opentelemetry.resource-attributes.deployment.environment}")
    private String environment;

    @TestConfiguration
    static class Routes {

        /** Logs on another thread than the one that received the request. */
        @Bean
        RouterFunction<ServerResponse> logContextRoutes() {
            return route()
                    .GET("/api/v1/test/kit-a/hop", request -> Mono.just(request.queryParam("marker").orElse("none"))
                            .publishOn(Schedulers.boundedElastic())
                            .doOnNext(marker -> log.info("hop marker={}", marker))
                            .flatMap(marker -> ServerResponse.ok().bodyValue(marker)))
                    .GET("/api/v1/test/kit-a/boom", request -> Mono.error(new IllegalStateException("boom-detail-" + RUN)))
                    .GET("/api/v1/test/kit-a/multi", request -> {
                        String marker = request.queryParam("marker").orElse("none");
                        log.info("multi marker={} {}", marker, "\"quoted\"\nINFO forged line");
                        return ServerResponse.ok().bodyValue(marker);
                    })
                    .build();
        }
    }

    private static List<JsonNode> hopLines(CapturedOutput output, String marker) {
        return LogLines.withMessage(output, "hop marker=" + marker);
    }

    private void hop(String subject, String traceId, String marker) {
        webTestClient.get().uri("/api/v1/test/kit-a/hop?marker=" + marker)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token(subject, "KIT-A"));
                    headers.set(HeaderNames.TRACE_ID, traceId);
                })
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("a line logged on another thread carries userId, traceId and Trace-Id")
    void everyLineCarriesUserIdAndTraceIds(CapturedOutput output) {
        hop("user-a", "t-single-" + RUN, "m-single-" + RUN);

        assertThat(hopLines(output, "m-single-" + RUN)).singleElement().satisfies(line -> {
            assertThat(line.path("userId").asString()).isEqualTo("user-a");
            assertThat(line.path("Trace-Id").asString()).isEqualTo("t-single-" + RUN);
            assertThat(line.path("traceId").asString()).isNotBlank();
            assertThat(line.path("thread_name").asString()).contains("boundedElastic");
        });
    }

    @Test
    @DisplayName("every line of a request carries service.name, service.version and deployment.environment")
    void everyLineCarriesTheResource(CapturedOutput output) {
        hop("user-a", "t-resource-" + RUN, "m-resource-" + RUN);

        List<JsonNode> lines = LogLines.withTraceId(output, "t-resource-" + RUN);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(2);
        assertThat(lines).allSatisfy(line -> {
            assertThat(line.path("service.name").asString()).isEqualTo(appName);
            assertThat(line.path("service.version").asString()).isEqualTo(serviceVersion);
            assertThat(line.path("deployment.environment").asString()).isEqualTo(environment);
        });
    }

    @Test
    @DisplayName("20 concurrent callers never see each other's userId or Trace-Id")
    void concurrentRequestsKeepTheirOwnContext(CapturedOutput output) {
        Flux.range(0, 20)
                .flatMap(i -> Mono.fromRunnable(() -> hop("user-" + i, "t-" + RUN + "-" + i, "m-par-" + RUN + "-" + i))
                        .subscribeOn(Schedulers.boundedElastic()), 20)
                .blockLast();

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
    @DisplayName("after requests end, later work on the same worker threads carries no userId")
    void noUserIdLeaksToTheNextRequest(CapturedOutput output) {
        Flux.range(0, 10)
                .flatMap(i -> Mono.fromRunnable(() -> hop("user-leak-" + i, "t-leak-" + RUN + "-" + i, "m-leak-" + RUN + "-" + i))
                        .subscribeOn(Schedulers.boundedElastic()), 10)
                .blockLast();

        // The server's hop handler ran on these shared workers with a userId in its context. Work
        // scheduled afterwards, with no caller, must find the MDC cleared on whichever worker runs it.
        Flux.range(0, 40)
                .flatMap(i -> Mono.fromRunnable(() -> log.info("probe marker=p-{}-{}", RUN, i))
                        .subscribeOn(Schedulers.boundedElastic()), 40)
                .blockLast();

        List<JsonNode> probes = LogLines.json(output).stream()
                .filter(line -> line.path("message").asString().startsWith("probe marker=p-" + RUN + "-"))
                .toList();
        assertThat(probes).as("probe lines (an empty list would pass for the wrong reason)").hasSize(40);
        assertThat(probes).allSatisfy(line -> assertThat(line.path("userId").isMissingNode())
                .as("userId on %s", line.path("thread_name").asString()).isTrue());
    }

    @Test
    @DisplayName("an unhandled error's stack trace keeps its class and its message (D17 amended 2026-11-24)")
    void stackTracesKeepTheirMessages(CapturedOutput output) {
        webTestClient.get().uri("/api/v1/test/kit-a/boom")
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
        webTestClient.get().uri("/api/v1/test/kit-a/multi?marker=" + marker)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isOk();

        assertThat(LogLines.withMessage(output, "multi marker=" + marker + " \"quoted\"\nINFO forged line"))
                .singleElement()
                .satisfies(line -> assertThat(line.path("message").asString()).contains("\n"));
        assertThat(output.getOut().lines()).noneMatch(line -> line.startsWith("INFO forged line"));
    }
}
