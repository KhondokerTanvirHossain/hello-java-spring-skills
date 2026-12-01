package {{root}}.integration.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import org.ff4j.core.Feature;
import org.ff4j.strategy.WhiteListStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import {{root}}.core.filters.HeaderNames;
import {{root}}.core.flags.FlagDocument;
import {{root}}.core.flags.FlagEngine;
import {{root}}.core.flags.Unreleased;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The route gate (P41, spec §4), reactive stack: default on; a released route whose flag is off is
 * 503 {@code FEATURE_DISABLED}; an {@code @Unreleased} route (or a functional route with the
 * {@code Unreleased} attribute) answers exactly like a route that does not exist until its flag is
 * on; the gate runs after security and a flag never widens access. Flags are set per test by
 * replacing the context's {@link FlagEngine} snapshot. The servlet stack's test of the same name
 * asks the same questions and expects the same answers.
 */
@DisplayName("Route gate")
@Import({FeatureGateIntegrationTest.Routes.class, FeatureGateIntegrationTest.FunctionalRoutes.class})
class FeatureGateIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/test/kit-a/flags";
    private static final String RELEASED = BASE + "/released";
    private static final String UNRELEASED = BASE + "/unreleased";
    private static final String UNRELEASED_ITEM = BASE + "/items/{id}";
    private static final String DOCTOR_ROUTE = "/api/v1/test/kit-b/flags/doctor";
    private static final String MISSING = BASE + "/missing";
    private static final String FN_RELEASED = BASE + "/fn/released";
    private static final String FN_UNRELEASED = BASE + "/fn/unreleased";
    private static final String FN_GROUP = BASE + "/fn/group";
    /** Headers that differ between any two responses: never compared. */
    private static final List<String> PER_RESPONSE_HEADERS = List.of(HeaderNames.TRACE_ID, HttpHeaders.DATE,
            HttpHeaders.CONTENT_LENGTH);
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private FlagEngine flagEngine;

    @Value("${spring.application.name}")
    private String appName;

    /** Test-only routes: released, unreleased, unreleased with a path variable, and one for the kit-b role. */
    @RestController
    static class Routes {

        @GetMapping(RELEASED)
        String released() {
            return "released";
        }

        @Unreleased
        @GetMapping(UNRELEASED)
        String unreleased() {
            return "unreleased";
        }

        @Unreleased
        @GetMapping(UNRELEASED_ITEM)
        String unreleasedItem(@PathVariable String id) {
            return id;
        }

        @GetMapping(DOCTOR_ROUTE)
        String doctor() {
            return "doctor";
        }
    }

    /** Test-only functional routes: released, unreleased, and an unreleased nested group. */
    @TestConfiguration
    static class FunctionalRoutes {

        @Bean
        RouterFunction<ServerResponse> gatedFunctionalRoutes() {
            return route()
                    .GET(FN_RELEASED, request -> ServerResponse.ok().bodyValue("fn-released"))
                    .GET(FN_UNRELEASED, request -> ServerResponse.ok().bodyValue("fn-unreleased"))
                    .withAttribute(Unreleased.class.getName(), true)
                    .path(FN_GROUP, group -> group.GET("/one", request -> ServerResponse.ok().bodyValue("fn-one")))
                    .withAttribute(Unreleased.class.getName(), true)
                    .build();
        }
    }

    @AfterEach
    void noFlags() {
        flagEngine.replace(FlagDocument.empty());
    }

    private void flags(Feature... features) {
        Map<String, Feature> byName = new TreeMap<>();
        Arrays.stream(features).forEach(feature -> byName.put(feature.getUid(), feature));
        flagEngine.replace(new FlagDocument(byName, Map.of()));
    }

    private static String flagOf(String pattern) {
        return "route.GET." + pattern;
    }

    private EntityExchangeResult<String> get(String uri, String token, String traceId) {
        return webTestClient.get().uri(uri)
                .headers(headers -> {
                    if (token != null) {
                        headers.setBearerAuth(token);
                    }
                    if (traceId != null) {
                        headers.set(HeaderNames.TRACE_ID, traceId);
                    }
                })
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private static String patient(String subject) {
        return TestJwts.token(subject, "KIT-A");
    }

    private static JsonNode error(EntityExchangeResult<String> result) {
        return JSON.readTree(result.getResponseBody()).path("error");
    }

    /** The response headers, without the ones that differ between any two responses. */
    private static Map<String, List<String>> comparableHeaders(EntityExchangeResult<String> result) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        result.getResponseHeaders().forEach(headers::put);
        PER_RESPONSE_HEADERS.forEach(headers::remove);
        return headers;
    }

    private static void assertLikeMissingRoute(EntityExchangeResult<String> gatedResult,
                                               EntityExchangeResult<String> missingResult, String path) {
        assertThat(missingResult.getStatus().value()).as("a route that does not exist").isEqualTo(404);
        assertThat(gatedResult.getStatus()).isEqualTo(missingResult.getStatus());
        JsonNode gated = JSON.readTree(gatedResult.getResponseBody());
        JsonNode absent = JSON.readTree(missingResult.getResponseBody());
        assertThat(gated.path("error").path("code").asString()).isEqualTo("HTTP_404");
        for (String field : List.of("type", "title", "status", "code", "detail")) {
            assertThat(gated.path("error").path(field)).as("error." + field).isEqualTo(absent.path("error").path(field));
        }
        assertThat(gated.path("success")).isEqualTo(absent.path("success"));
        assertThat(gated.path("status")).isEqualTo(absent.path("status"));
        assertThat(gated.path("error").path("instance").asString()).isEqualTo(path);
        assertThat(comparableHeaders(gatedResult)).isEqualTo(comparableHeaders(missingResult));
    }

    @Test
    @DisplayName("a route with no flag answers (default on)")
    void noFlagAnswers() {
        EntityExchangeResult<String> result = get(RELEASED, patient("u1"), null);

        assertThat(result.getStatus().value()).isEqualTo(200);
        assertThat(result.getResponseBody()).isEqualTo("released");
    }

    @Test
    @DisplayName("a released route whose flag is off is 503 FEATURE_DISABLED in the envelope")
    void flagOffIs503FeatureDisabled() {
        flags(new Feature(flagOf(RELEASED), false));

        EntityExchangeResult<String> result = get(RELEASED, patient("u1"), null);

        assertThat(result.getStatus().value()).isEqualTo(503);
        JsonNode error = error(result);
        assertThat(error.path("code").asString()).isEqualTo("FEATURE_DISABLED");
        assertThat(error.path("status").asInt()).isEqualTo(503);
        assertThat(error.path("detail").asString()).isEqualTo(flagOf(RELEASED));
    }

    @Test
    @DisplayName("an @Unreleased route with no flag answers exactly like a route that does not exist")
    void unreleasedWithoutFlagIs404LikeMissingRoute() {
        assertLikeMissingRoute(get(UNRELEASED, patient("u1"), null), get(MISSING, patient("u1"), null), UNRELEASED);
    }

    @Test
    @DisplayName("an @Unreleased route whose flag is on answers")
    void unreleasedWithFlagOnAnswers() {
        flags(new Feature(flagOf(UNRELEASED), true));

        EntityExchangeResult<String> result = get(UNRELEASED, patient("u1"), null);

        assertThat(result.getStatus().value()).isEqualTo(200);
        assertThat(result.getResponseBody()).isEqualTo("unreleased");
    }

    @Test
    @DisplayName("an @Unreleased route without a token is 401, like a route that does not exist: security runs first")
    void unreleasedWithoutTokenIs401() {
        EntityExchangeResult<String> unreleased = get(UNRELEASED, null, null);
        EntityExchangeResult<String> missing = get(MISSING, null, null);

        assertThat(unreleased.getStatus().value()).isEqualTo(401);
        assertThat(missing.getStatus().value()).isEqualTo(401);
        assertThat(error(unreleased).path("code").asString()).isEqualTo("AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a flag's permission never widens access: a kit-a caller on a kit-b route stays 403; it only narrows")
    void flagPermissionNeverWidensAccess() {
        flags(new Feature(flagOf(DOCTOR_ROUTE), true, null, null, List.of("KIT-A")));

        EntityExchangeResult<String> patient = get(DOCTOR_ROUTE, patient("u1"), null);
        EntityExchangeResult<String> doctor = get(DOCTOR_ROUTE, TestJwts.token("d1", "KIT-B"), null);

        assertThat(patient.getStatus().value()).isEqualTo(403);
        assertThat(error(patient).path("code").asString()).isEqualTo("AUTH_FORBIDDEN");
        assertThat(doctor.getStatus().value()).as("the flag is off for a caller without its permission").isEqualTo(503);
    }

    @Test
    @DisplayName("a whitelist targets the caller: on for u1, 503 for u2")
    void whitelistTargetsCaller() {
        flags(new Feature(flagOf(RELEASED), true, null, null, null, new WhiteListStrategy("u1")));

        assertThat(get(RELEASED, patient("u1"), null).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> other = get(RELEASED, patient("u2"), null);
        assertThat(other.getStatus().value()).isEqualTo(503);
        assertThat(error(other).path("code").asString()).isEqualTo("FEATURE_DISABLED");
    }

    @Test
    @DisplayName("each refusal logs one WARN line with the flag, the pattern and the trace id, and no request value")
    void refusalLogsOneWarnWithoutValues() throws Exception {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String unreleasedTrace = "t-gate-404-" + run;
        String disabledTrace = "t-gate-503-" + run;
        flags(new Feature(flagOf(RELEASED), false));

        assertThat(get(BASE + "/items/01712345678?mobile=01799999999", patient("u1"), unreleasedTrace)
                .getStatus().value()).isEqualTo(404);
        assertThat(get(RELEASED + "?mobile=01799999999", patient("u1"), disabledTrace).getStatus().value())
                .isEqualTo(503);

        List<JsonNode> lines = Files.readAllLines(Path.of(System.getProperty("LOG_DIR"), appName, "app-json.log"))
                .stream().map(JSON::readTree).toList();
        assertGateLine(lines, unreleasedTrace, "UNRELEASED", UNRELEASED_ITEM);
        assertGateLine(lines, disabledTrace, "DISABLED", RELEASED);
    }

    @Test
    @DisplayName("functional routes are gated: the Unreleased route attribute, on a route or a nested group, and a switched-off route")
    void functionalRouteIsGated() {
        assertThat(get(FN_RELEASED, patient("u1"), null).getResponseBody()).isEqualTo("fn-released");
        assertLikeMissingRoute(get(FN_UNRELEASED, patient("u1"), null), get(MISSING, patient("u1"), null),
                FN_UNRELEASED);
        assertLikeMissingRoute(get(FN_GROUP + "/one", patient("u1"), null), get(MISSING, patient("u1"), null),
                FN_GROUP + "/one");

        flags(new Feature(flagOf(FN_RELEASED), false), new Feature(flagOf(FN_UNRELEASED), true),
                new Feature(flagOf(FN_GROUP + "/one"), true));

        EntityExchangeResult<String> switchedOff = get(FN_RELEASED, patient("u1"), null);
        assertThat(switchedOff.getStatus().value()).isEqualTo(503);
        assertThat(error(switchedOff).path("code").asString()).isEqualTo("FEATURE_DISABLED");
        assertThat(get(FN_UNRELEASED, patient("u1"), null).getResponseBody()).isEqualTo("fn-unreleased");
        assertThat(get(FN_GROUP + "/one", patient("u1"), null).getResponseBody()).isEqualTo("fn-one");
    }

    private static void assertGateLine(List<JsonNode> lines, String traceId, String decision, String pattern) {
        List<JsonNode> gate = lines.stream()
                .filter(line -> traceId.equals(line.path("Trace-Id").asString()))
                .filter(line -> line.path("message").asString().startsWith("Route refused"))
                .toList();
        assertThat(gate).as("the gate's lines for " + traceId).singleElement().satisfies(line -> {
            assertThat(line.path("level").asString()).isEqualTo("WARN");
            assertThat(line.path("message").asString())
                    .contains("decision=" + decision)
                    .contains("flag=" + flagOf(pattern))
                    .contains("pattern=" + pattern)
                    .contains("traceId=" + traceId)
                    .doesNotContain("01712345678")
                    .doesNotContain("01799999999");
        });
    }
}
