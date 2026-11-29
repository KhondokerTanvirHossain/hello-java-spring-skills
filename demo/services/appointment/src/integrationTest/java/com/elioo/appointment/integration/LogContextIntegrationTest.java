package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.integration.security.TestJwts;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What reaches the log files (GUIDE §7, decided: D17, D18), read from the files themselves:
 * every line after authentication carries the caller and the trace ids, on every thread and
 * under concurrency, and a stack trace carries no exception message.
 */
@DisplayName("Log context and content, read from the log files")
@Import(LogContextIntegrationTest.Routes.class)
class LogContextIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(LogContextIntegrationTest.class);
    private static final JsonMapper JSON = new JsonMapper();
    /** The log files outlive a run (a second run without a clean appends): markers are per run. */
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);

    @Value("${spring.application.name}")
    private String appName;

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
                    .build();
        }
    }

    private Path logFile(String name) {
        return Path.of(System.getProperty("LOG_DIR"), appName, name);
    }

    private List<JsonNode> jsonLines() throws Exception {
        return Files.readAllLines(logFile("app-json.log")).stream().map(JSON::readTree).toList();
    }

    private List<JsonNode> hopLines(String marker) throws Exception {
        return jsonLines().stream()
                .filter(line -> ("hop marker=" + marker).equals(line.path("message").asString()))
                .toList();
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
    void everyLineCarriesUserIdAndTraceIds() throws Exception {
        hop("user-a", "t-single-" + RUN, "m-single-" + RUN);

        assertThat(hopLines("m-single-" + RUN)).singleElement().satisfies(line -> {
            assertThat(line.path("userId").asString()).isEqualTo("user-a");
            assertThat(line.path("Trace-Id").asString()).isEqualTo("t-single-" + RUN);
            assertThat(line.path("traceId").asString()).isNotBlank();
            assertThat(line.path("thread_name").asString()).contains("boundedElastic");
        });
    }

    @Test
    @DisplayName("20 concurrent callers never see each other's userId or Trace-Id")
    void concurrentRequestsKeepTheirOwnContext() throws Exception {
        Flux.range(0, 20)
                .flatMap(i -> Mono.fromRunnable(() -> hop("user-" + i, "t-" + RUN + "-" + i, "m-par-" + RUN + "-" + i))
                        .subscribeOn(Schedulers.boundedElastic()), 20)
                .blockLast();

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
    @DisplayName("after requests end, later work on the same worker threads carries no userId")
    void noUserIdLeaksToTheNextRequest() throws Exception {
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

        List<JsonNode> probes = jsonLines().stream()
                .filter(line -> line.path("message").asString().startsWith("probe marker=p-" + RUN + "-"))
                .toList();
        assertThat(probes).as("probe lines (an empty list would pass for the wrong reason)").hasSize(40);
        assertThat(probes).allSatisfy(line -> assertThat(line.path("userId").isMissingNode())
                .as("userId on %s", line.path("thread_name").asString()).isTrue());
    }

    @Test
    @DisplayName("an unhandled error's stack trace keeps its class and its message, in both files (D17 amended 2026-11-24)")
    void stackTracesKeepTheirMessages() throws Exception {
        webTestClient.get().uri("/api/v1/test/kit-a/boom")
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a", "KIT-A"));
                    headers.set(HeaderNames.TRACE_ID, "t-boom-" + RUN);
                })
                .exchange()
                .expectStatus().isEqualTo(500);

        String expected = "java.lang.IllegalStateException: boom-detail-" + RUN;
        List<JsonNode> boomLines = jsonLines().stream()
                .filter(line -> ("t-boom-" + RUN).equals(line.path("Trace-Id").asString()))
                .toList();
        assertThat(boomLines).as("this request's lines (an empty list would fail for the wrong reason)").isNotEmpty();
        assertThat(boomLines).anySatisfy(line ->
                assertThat(line.path("stack_trace").asString()).contains(expected));

        String errorLog = Files.readString(logFile("error.log"));
        assertThat(errorLog).contains(expected);
    }
}
