package com.elioo.appointment.integration.tenancy;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.security.TestJwts;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

/**
 * The {@code tenant} metric tag (P51): a low-cardinality tag on the meters {@code elioo.tenancy.tenant-tagged-metrics}
 * lists (default {@code http.server.requests}) and on no other. A request with no tenant is tagged {@code none}, so
 * the meter's tag keys never differ. The servlet stack's test of the same name asks the same questions and expects
 * the same answers.
 */
@DisplayName("Tenant metric tag")
@AutoConfigureMetrics
@Import(TenantMetricsIntegrationTest.Routes.class)
@TestPropertySource(properties = "elioo.test.context=tenant-metrics")
class TenantMetricsIntegrationTest extends AbstractIntegrationTest {

    private static final String TENANT_PATH = "/api/v1/test/kit-a/tenant-metrics";
    private static final String PUBLIC_PATH = "/api/v1/test/public/tenant-metrics";
    private static final String DOWNSTREAM_PATH = "/downstream";

    /** The stand-in downstream service. Never stopped: the cached context's client points at it. */
    static final WireMockServer DOWNSTREAM =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    static {
        DOWNSTREAM.start();
    }

    /** One route on each side of the tenant line; both call the downstream, so {@code http.client.requests} is recorded. */
    @TestConfiguration
    static class Routes {

        @Bean
        RouterFunction<ServerResponse> tenantMetricsRoutes(WebClient.Builder builder) {
            WebClient downstream = builder.baseUrl("http://localhost:" + DOWNSTREAM.port()).build();
            return route()
                    .GET(TENANT_PATH, request -> call(downstream))
                    .GET(PUBLIC_PATH, request -> call(downstream))
                    .build();
        }

        private static Mono<ServerResponse> call(WebClient downstream) {
            return downstream.get().uri(DOWNSTREAM_PATH).retrieve().toBodilessEntity().then(ServerResponse.ok().bodyValue("ok"));
        }
    }

    @Autowired
    private MeterRegistry meterRegistry;

    @BeforeEach
    void downstreamAnswers() {
        DOWNSTREAM.resetAll();
        DOWNSTREAM.stubFor(get(urlEqualTo(DOWNSTREAM_PATH)).willReturn(aResponse().withStatus(200)));
    }

    private void awaitTimer(String name, String uri, String tenant) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meterRegistry.find(name).tag("uri", uri).tag("tenant", tenant).timer())
                        .as("the %s timer for %s with tenant=%s", name, uri, tenant).isNotNull());
    }

    @Test
    @DisplayName("http.server.requests carries the caller's tenant")
    void httpServerRequestsCarryTenantTag() {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "alpha", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isOk();
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-b", "beta", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isOk();

        awaitTimer("http.server.requests", TENANT_PATH, "alpha");
        awaitTimer("http.server.requests", TENANT_PATH, "beta");
    }

    @Test
    @DisplayName("a meter the property does not list carries no tenant tag: the client's, and every other")
    void otherMetersCarryNoTenantTag() {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "alpha", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isOk();

        awaitTimer("http.server.requests", TENANT_PATH, "alpha");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meterRegistry.find("http.client.requests").timers()).as("http.client.requests timers (none would pass for nothing)").isNotEmpty());
        assertThat(meterRegistry.find("http.client.requests").timers()).allSatisfy(timer ->
                assertThat(timer.getId().getTag("tenant")).as("tenant tag of %s", timer.getId()).isNull());
        assertThat(meterRegistry.getMeters()).filteredOn(meter -> !"http.server.requests".equals(meter.getId().getName()))
                .as("meters other than http.server.requests").isNotEmpty()
                .allSatisfy(meter -> assertThat(tenantTag(meter)).as("tenant tag of %s", meter.getId()).isNull());
    }

    private static String tenantTag(Meter meter) {
        return meter.getId().getTag("tenant");
    }

    @Test
    @DisplayName("a request with no caller is tagged tenant=none")
    void anonymousIsTaggedNone() {
        webTestClient.get().uri(PUBLIC_PATH).exchange().expectStatus().isOk();

        awaitTimer("http.server.requests", PUBLIC_PATH, "none");
    }
}
