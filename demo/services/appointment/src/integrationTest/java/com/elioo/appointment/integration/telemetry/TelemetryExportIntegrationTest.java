package com.elioo.appointment.integration.telemetry;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.security.TestJwts;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Traces and metrics leave the service over OTLP (P43), proved against a stand-in Collector
 * (WireMock): spans and metrics reach {@code <OTEL_EXPORTER_OTLP_ENDPOINT>/v1/traces} and
 * {@code /v1/metrics} with the service's resource, server latency is a histogram, and a Collector
 * that is slow or refuses connections never fails or slows a request (Review Focus 1). The
 * servlet stack's test of the same name asks the same questions and expects the same answers.
 *
 * <p>OTLP bodies are protobuf; their attribute keys and values are UTF-8 inside, so they are read
 * as raw bytes.
 */
@DisplayName("Telemetry export over OTLP")
@AutoConfigureMetrics
@Import(TelemetryExportIntegrationTest.Routes.class)
class TelemetryExportIntegrationTest extends AbstractIntegrationTest {

    private static final String PATH = "/api/v1/appointment/patient/telemetry";
    private static final String TRACES = "/v1/traces";
    private static final String METRICS = "/v1/metrics";
    private static final String VERSION = "9.9.9-test";
    private static final String ENVIRONMENT = "kit-test";

    /** The stand-in Collector. Never stopped: the cached context keeps exporting to it until the run ends. */
    static final WireMockServer COLLECTOR =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    static {
        COLLECTOR.start();
    }

    /** Overrides the base: export on, to the stand-in, often enough to see within seconds. */
    @DynamicPropertySource
    static void collector(DynamicPropertyRegistry registry) {
        // The environment variable the kit's endpoints are built from, so its placeholders are proved too.
        registry.add("OTEL_EXPORTER_OTLP_ENDPOINT", () -> "http://localhost:" + COLLECTOR.port());
        registry.add("management.tracing.export.otlp.enabled", () -> "true");
        registry.add("management.otlp.metrics.export.enabled", () -> "true");
        registry.add("management.opentelemetry.tracing.export.schedule-delay", () -> "200ms");
        registry.add("management.otlp.metrics.export.step", () -> "1s");
        registry.add("SERVICE_VERSION", () -> VERSION);
        registry.add("DEPLOYMENT_ENVIRONMENT", () -> ENVIRONMENT);
    }

    @TestConfiguration
    static class Routes {

        @Bean
        RouterFunction<ServerResponse> telemetryRoute() {
            return route().GET(PATH, request -> ServerResponse.ok().bodyValue("ok")).build();
        }
    }

    /** A Collector that fails: slow (5 s per export) or refusing connections. */
    enum FailingCollector {
        SLOW(aResponse().withStatus(200).withFixedDelay(5000)),
        REFUSING(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

        private final ResponseDefinitionBuilder answer;

        FailingCollector(ResponseDefinitionBuilder answer) {
            this.answer = answer;
        }
    }

    @Autowired
    private MeterRegistry meterRegistry;

    @Value("${spring.application.name}")
    private String appName;

    @BeforeEach
    void healthyCollector() {
        collectorAnswers(aResponse().withStatus(200));
    }

    private static void collectorAnswers(ResponseDefinitionBuilder answer) {
        COLLECTOR.resetAll();
        COLLECTOR.stubFor(post(urlEqualTo(TRACES)).willReturn(answer));
        COLLECTOR.stubFor(post(urlEqualTo(METRICS)).willReturn(answer));
    }

    private void call(String traceparent) {
        webTestClient.get().uri(PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-a", "PATIENT"));
                    if (traceparent != null) {
                        headers.set("traceparent", traceparent);
                    }
                })
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class).isEqualTo("ok");
    }

    private static List<byte[]> bodies(String path) {
        return COLLECTOR.findAll(postRequestedFor(urlEqualTo(path))).stream().map(LoggedRequest::getBody).toList();
    }

    @Test
    @DisplayName("a request's span reaches the Collector with the service's resource")
    void tracesReachTheCollectorWithTheResource() {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        call("00-" + traceId + "-00f067aa0ba902b7-01");

        byte[] traceIdBytes = HexFormat.of().parseHex(traceId);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(bodies(TRACES)).as("a /v1/traces body with trace %s", traceId)
                        .anySatisfy(body -> {
                            assertThat(indexOf(body, traceIdBytes, 0)).isNotNegative();
                            assertResource(body);
                        }));
    }

    @Test
    @DisplayName("metrics reach the Collector with the service's resource")
    void metricsReachTheCollectorWithTheResource() {
        call(null);

        byte[] serverRequests = utf8("http.server.requests");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(bodies(METRICS)).as("a /v1/metrics body with http.server.requests")
                        .anySatisfy(body -> {
                            assertThat(indexOf(body, serverRequests, 0)).isNotNegative();
                            assertResource(body);
                        }));
    }

    @Test
    @DisplayName("server latency is recorded as a histogram")
    void serverLatencyIsAHistogram() {
        call(null);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            Timer timer = meterRegistry.find("http.server.requests").tag("uri", PATH).timer();
            assertThat(timer).as("the http.server.requests timer for %s", PATH).isNotNull();
            assertThat(timer.takeSnapshot().histogramCounts()).isNotEmpty();
        });
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(FailingCollector.class)
    @DisplayName("a slow or refusing Collector never fails or slows a request")
    void aFailingCollectorNeverFailsOrSlowsARequest(FailingCollector collector) {
        call(null);   // warm-up against a healthy Collector: the timing below measures the Collector, not the JIT
        collectorAnswers(collector.answer);
        try {
            long start = System.nanoTime();
            for (int i = 0; i < 20; i++) {
                call(null);
            }
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertThat(elapsed).as("20 requests against a %s Collector", collector).isLessThan(Duration.ofSeconds(3));
            // The exporters did meet the failing Collector, or the timing would prove nothing.
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(bodies(TRACES)).isNotEmpty());
        } finally {
            // The cached context keeps exporting while later test classes run: to a healthy Collector.
            collectorAnswers(aResponse().withStatus(200));
        }
    }

    /** The three resource attributes P43 puts on every signal. */
    private void assertResource(byte[] body) {
        assertThat(hasAttribute(body, "service.name", appName)).as("service.name=%s", appName).isTrue();
        assertThat(hasAttribute(body, "service.version", VERSION)).as("service.version=%s", VERSION).isTrue();
        assertThat(hasAttribute(body, "deployment.environment", ENVIRONMENT))
                .as("deployment.environment=%s", ENVIRONMENT).isTrue();
    }

    /**
     * The key, then its string value within the next few bytes: a protobuf KeyValue frames the
     * value with a tag and two lengths, so a value elsewhere in the body does not count.
     */
    private static boolean hasAttribute(byte[] body, String key, String value) {
        byte[] k = utf8(key);
        byte[] v = utf8(value);
        for (int at = indexOf(body, k, 0); at >= 0; at = indexOf(body, k, at + 1)) {
            int valueAt = indexOf(body, v, at + k.length);
            if (valueAt >= 0 && valueAt - (at + k.length) <= 8) {
                return true;
            }
        }
        return false;
    }

    private static int indexOf(byte[] body, byte[] part, int from) {
        outer:
        for (int i = from; i <= body.length - part.length; i++) {
            for (int j = 0; j < part.length; j++) {
                if (body[i + j] != part[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
