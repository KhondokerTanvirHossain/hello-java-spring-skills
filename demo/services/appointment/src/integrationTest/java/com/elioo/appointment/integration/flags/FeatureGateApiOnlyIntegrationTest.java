package com.elioo.appointment.integration.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.ff4j.core.Feature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.core.flags.FlagDocument;
import com.elioo.appointment.core.flags.FlagEngine;
import com.elioo.appointment.core.flags.Unreleased;
import com.elioo.appointment.integration.AbstractIntegrationTest;

/**
 * The route gate (P41) in a service that serves no static resources
 * ({@code spring.web.resources.add-mappings=false}, common for an API), with a CORS policy: no
 * catch-all mapping answers after the functional routes, so an unreleased functional route must
 * still answer exactly like a route that does not exist (a GET 404, a preflight 403, the same
 * headers) and its handler must never run.
 */
@DisplayName("Route gate, without static resources")
@TestPropertySource(properties = "spring.web.resources.add-mappings=false")
@Import({FeatureGateApiOnlyIntegrationTest.FunctionalRoutes.class, FeatureGateIntegrationTest.CorsPolicy.class})
class FeatureGateApiOnlyIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/test/public/flags/api-only";
    private static final String FN_UNRELEASED = BASE + "/fn-unreleased";
    private static final String MISSING = BASE + "/missing";
    private static final String OTHER_ORIGIN = "https://elsewhere.example.org";
    /** How many times the unreleased route's handler ran. */
    private static final AtomicInteger CALLS = new AtomicInteger();

    @Autowired
    private FlagEngine flagEngine;

    /** One unreleased functional route, open to all, that counts its calls. */
    @TestConfiguration
    static class FunctionalRoutes {

        @Bean
        RouterFunction<ServerResponse> apiOnlyUnreleasedRoute() {
            return route()
                    .GET(FN_UNRELEASED, request -> {
                        CALLS.incrementAndGet();
                        return ServerResponse.ok().bodyValue("fn-unreleased");
                    })
                    .withAttribute(Unreleased.class.getName(), true)
                    .build();
        }
    }

    @BeforeEach
    void noCalls() {
        CALLS.set(0);
    }

    @AfterEach
    void noFlags() {
        flagEngine.replace(FlagDocument.empty());
    }

    private EntityExchangeResult<String> get(String uri, String origin) {
        return webTestClient.get().uri(uri)
                .headers(headers -> {
                    if (origin != null) {
                        headers.setOrigin(origin);
                    }
                })
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private EntityExchangeResult<String> preflight(String uri, String origin) {
        return webTestClient.method(HttpMethod.OPTIONS).uri(uri)
                .header(HttpHeaders.ORIGIN, origin)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    @Test
    @DisplayName("a GET to an unreleased functional route answers like a missing route, with or without an Origin, and never runs")
    void unreleasedFunctionalRouteIsMissing() {
        EntityExchangeResult<String> missing = get(MISSING, null);
        assertThat(missing.getStatus().value()).isEqualTo(404);

        FeatureGateIntegrationTest.assertSameAnswer(get(FN_UNRELEASED, null), missing, FN_UNRELEASED);
        FeatureGateIntegrationTest.assertSameAnswer(get(FN_UNRELEASED, FeatureGateIntegrationTest.ALLOWED_ORIGIN),
                get(MISSING, FeatureGateIntegrationTest.ALLOWED_ORIGIN), FN_UNRELEASED);
        FeatureGateIntegrationTest.assertSameAnswer(get(FN_UNRELEASED, OTHER_ORIGIN), get(MISSING, OTHER_ORIGIN),
                FN_UNRELEASED);
        assertThat(CALLS.get()).as("the unreleased handler's calls").isZero();
    }

    @Test
    @DisplayName("a CORS preflight to an unreleased functional route answers like one to a missing route")
    void preflightToUnreleasedFunctionalRouteIsMissing() {
        EntityExchangeResult<String> missing = preflight(MISSING, FeatureGateIntegrationTest.ALLOWED_ORIGIN);
        assertThat(missing.getStatus().value()).isEqualTo(403);

        FeatureGateIntegrationTest.assertSameAnswer(preflight(FN_UNRELEASED, FeatureGateIntegrationTest.ALLOWED_ORIGIN),
                missing, FN_UNRELEASED);
        FeatureGateIntegrationTest.assertSameAnswer(preflight(FN_UNRELEASED, OTHER_ORIGIN),
                preflight(MISSING, OTHER_ORIGIN), FN_UNRELEASED);
        assertThat(CALLS.get()).as("the unreleased handler's calls").isZero();
    }

    @Test
    @DisplayName("with its flag on, the route answers and its preflight gets the CORS policy's answer")
    void unreleasedWithFlagOnAnswers() {
        flagEngine.replace(new FlagDocument(Map.of("route.GET." + FN_UNRELEASED,
                new Feature("route.GET." + FN_UNRELEASED, true)), Map.of()));

        assertThat(get(FN_UNRELEASED, null).getResponseBody()).isEqualTo("fn-unreleased");
        assertThat(CALLS.get()).isEqualTo(1);
        EntityExchangeResult<String> preflight = preflight(FN_UNRELEASED, FeatureGateIntegrationTest.ALLOWED_ORIGIN);
        assertThat(preflight.getStatus().value()).isEqualTo(200);
        assertThat(preflight.getResponseHeaders().getAccessControlAllowOrigin())
                .isEqualTo(FeatureGateIntegrationTest.ALLOWED_ORIGIN);
    }
}
