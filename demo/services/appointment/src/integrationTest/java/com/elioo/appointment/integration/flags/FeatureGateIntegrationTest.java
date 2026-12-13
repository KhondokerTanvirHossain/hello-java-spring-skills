package com.elioo.appointment.integration.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.ff4j.core.Feature;
import org.ff4j.strategy.WhiteListStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springdoc.core.annotations.RouterOperation;
import org.springdoc.core.annotations.RouterOperations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.config.CorsRegistry;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.flags.FlagDocument;
import com.elioo.appointment.core.flags.FlagEngine;
import com.elioo.appointment.core.flags.Unreleased;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.LogLines;
import com.elioo.appointment.integration.TestTraceparents;
import com.elioo.appointment.integration.security.TestJwts;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The route gate (P41, spec §4), reactive stack: default on; a released route whose flag is off
 * is 503 {@code FEATURE_DISABLED}; an {@code @Unreleased} route is answered exactly like a route
 * that does not exist (any method, {@code OPTIONS}, the {@code Allow} header, the logs) until its
 * flag is on, and so is a functional route with the {@code Unreleased} attribute; {@code HEAD}
 * follows the {@code GET} route's flag; the gate runs after security and a flag never widens
 * access. Flags are set per test by replacing the context's {@link FlagEngine} snapshot. The
 * servlet stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Route gate")
@ExtendWith(OutputCaptureExtension.class)
@Import({FeatureGateIntegrationTest.Routes.class, FeatureGateIntegrationTest.FunctionalRoutes.class,
    FeatureGateIntegrationTest.CorsPolicy.class})
class FeatureGateIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/test/kit-a/flags";
    private static final String RELEASED = BASE + "/released";
    private static final String UNRELEASED = BASE + "/unreleased";
    private static final String UNRELEASED_ITEM = BASE + "/items/{id}";
    private static final String MIXED = BASE + "/mixed";
    private static final String ANY_METHOD = BASE + "/any";
    private static final String RELEASED_BODY = BASE + "/released-body";
    private static final String RELEASED_PAGED = BASE + "/released-paged";
    private static final String DOCTOR_ROUTE = "/api/v1/test/kit-b/flags/doctor";
    private static final String MISSING = BASE + "/missing";
    private static final String FN_RELEASED = BASE + "/fn/released";
    private static final String FN_UNRELEASED = BASE + "/fn/unreleased";
    private static final String FN_GROUP = BASE + "/fn/group";
    private static final String FN_REGEX = BASE + "/fn/regex/{id:[0-9]{2,4}}";
    /** The regex route as a hand-written {@code @RouterOperation} names it: no regex, a trailing slash. */
    private static final String FN_REGEX_DOC = BASE + "/fn/regex/{id}/";
    private static final String PUBLIC_RELEASED = "/api/v1/test/public/flags/released";
    private static final String PUBLIC_FN_RELEASED = "/api/v1/test/public/flags/fn-released";
    private static final String PUBLIC_FN_UNRELEASED = "/api/v1/test/public/flags/fn-unreleased";
    private static final String PUBLIC_MISSING = "/api/v1/test/public/flags/missing";
    /** Headers that differ between any two responses: never compared. */
    private static final List<String> PER_RESPONSE_HEADERS = List.of(HeaderNames.TRACE_ID, HttpHeaders.DATE,
            HttpHeaders.CONTENT_LENGTH);
    private static final JsonMapper JSON = new JsonMapper();
    /** The one origin the test CORS policy allows. */
    static final String ALLOWED_ORIGIN = "https://app.example.org";

    @Autowired
    private FlagEngine flagEngine;

    @Value("${spring.application.name}")
    private String service;

    /** A body only the unreleased POST takes: its schema must not reach the API docs. */
    record UnreleasedBody(String codeName) {
    }

    /** A body a released route takes: its schema stays in the API docs. */
    record ReleasedBody(String name) {
    }

    /**
     * Test-only routes: released, unreleased, unreleased with a path variable, a path with a released
     * GET and an unreleased POST (with its own body and tag), a route for any method, a released POST
     * with a body, one for the kit-b role, and a public released one.
     */
    @RestController
    static class Routes {

        @GetMapping(RELEASED)
        String released() {
            return "released";
        }

        @GetMapping(RELEASED_PAGED)
        int releasedPaged(Pageable pageable) {
            return pageable.getPageSize();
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

        @GetMapping(MIXED)
        String mixedGet() {
            return "mixed";
        }

        @Unreleased
        @Tag(name = "unreleased-only", description = "Only unreleased operations")
        @PostMapping(MIXED)
        String mixedPost(@RequestBody(required = false) UnreleasedBody body) {
            return "mixed-post";
        }

        @RequestMapping(ANY_METHOD)
        String anyMethod() {
            return "any";
        }

        @PostMapping(RELEASED_BODY)
        String releasedBody(@RequestBody ReleasedBody body) {
            return body.name();
        }

        @GetMapping(DOCTOR_ROUTE)
        String doctor() {
            return "doctor";
        }

        @GetMapping(PUBLIC_RELEASED)
        String publicReleased() {
            return "public-released";
        }
    }

    /**
     * Test-only functional routes: released, unreleased, and an unreleased nested group, each
     * documented for springdoc (it lists functional routes only through {@code @RouterOperation}).
     */
    @TestConfiguration
    static class FunctionalRoutes {

        @Bean
        @RouterOperations({
            @RouterOperation(path = FN_RELEASED, method = RequestMethod.GET, operation = @Operation(operationId = "fnReleased")),
            @RouterOperation(path = FN_UNRELEASED, method = RequestMethod.GET,
                operation = @Operation(operationId = "fnUnreleased")),
            @RouterOperation(path = FN_GROUP + "/one", method = RequestMethod.GET,
                operation = @Operation(operationId = "fnGroupOne")),
            @RouterOperation(path = FN_REGEX_DOC, method = RequestMethod.GET, operation = @Operation(operationId = "fnRegex"))
        })
        RouterFunction<ServerResponse> gatedFunctionalRoutes() {
            return route()
                    .GET(FN_RELEASED, request -> ServerResponse.ok().bodyValue("fn-released"))
                    .GET(FN_UNRELEASED, request -> ServerResponse.ok().bodyValue("fn-unreleased"))
                    .withAttribute(Unreleased.class.getName(), true)
                    .path(FN_GROUP, group -> group.GET("/one", request -> ServerResponse.ok().bodyValue("fn-one")))
                    .withAttribute(Unreleased.class.getName(), true)
                    .GET(FN_REGEX, request -> ServerResponse.ok().bodyValue("fn-regex"))
                    .withAttribute(Unreleased.class.getName(), true)
                    .GET(PUBLIC_FN_UNRELEASED, request -> ServerResponse.ok().bodyValue("public-fn"))
                    .withAttribute(Unreleased.class.getName(), true)
                    .GET(PUBLIC_FN_RELEASED, request -> ServerResponse.ok().bodyValue("public-fn-released"))
                    .build();
        }
    }

    /**
     * A CORS policy on the test routes, as a service would configure one: every handler mapping
     * applies it, so a preflight is answered by whichever mapping matches.
     */
    @TestConfiguration
    static class CorsPolicy implements WebFluxConfigurer {

        @Override
        public void addCorsMappings(CorsRegistry registry) {
            registry.addMapping("/api/v1/test/**").allowedOrigins(ALLOWED_ORIGIN).allowedMethods("GET", "POST");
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

    private EntityExchangeResult<String> send(HttpMethod method, String uri, String token, String traceId) {
        return webTestClient.method(method).uri(uri)
                .headers(headers -> {
                    if (token != null) {
                        headers.setBearerAuth(token);
                    }
                    if (traceId != null) {
                        headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                    }
                })
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private EntityExchangeResult<String> get(String uri, String token) {
        return send(HttpMethod.GET, uri, token, null);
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

    private static Set<String> allowOf(EntityExchangeResult<String> result) {
        return result.getResponseHeaders().getOrEmpty(HttpHeaders.ALLOW).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .collect(Collectors.toSet());
    }

    /**
     * The gated answer is the reference answer: status, headers and envelope, all but the path in
     * {@code instance} and the per-response headers.
     */
    static void assertSameAnswer(EntityExchangeResult<String> gatedResult,
                                         EntityExchangeResult<String> referenceResult, String gatedPath) {
        assertThat(gatedResult.getStatus()).isEqualTo(referenceResult.getStatus());
        assertThat(comparableHeaders(gatedResult)).isEqualTo(comparableHeaders(referenceResult));
        String referenceBody = referenceResult.getResponseBody();
        if (referenceBody == null || referenceBody.isEmpty()) {
            assertThat(gatedResult.getResponseBody()).isNullOrEmpty();
            return;
        }
        JsonNode gated = JSON.readTree(gatedResult.getResponseBody());
        JsonNode reference = JSON.readTree(referenceBody);
        for (String field : List.of("type", "title", "status", "code", "detail")) {
            assertThat(gated.path("error").path(field)).as("error." + field)
                    .isEqualTo(reference.path("error").path(field));
        }
        assertThat(gated.path("success")).isEqualTo(reference.path("success"));
        assertThat(gated.path("status")).isEqualTo(reference.path("status"));
        if (reference.path("error").has("instance")) {
            assertThat(gated.path("error").path("instance").asString()).isEqualTo(gatedPath);
        }
    }

    @Test
    @DisplayName("a route with no flag answers (default on)")
    void noFlagAnswers() {
        EntityExchangeResult<String> result = get(RELEASED, patient("u1"));

        assertThat(result.getStatus().value()).isEqualTo(200);
        assertThat(result.getResponseBody()).isEqualTo("released");
    }

    @Test
    @DisplayName("a released route whose flag is off is 503 FEATURE_DISABLED in the envelope, naming neither the flag nor the route")
    void flagOffIs503FeatureDisabled() {
        flags(new Feature(flagOf(RELEASED), false));

        EntityExchangeResult<String> result = get(RELEASED, patient("u1"));

        assertThat(result.getStatus().value()).isEqualTo(503);
        JsonNode error = error(result);
        assertThat(error.path("code").asString()).isEqualTo("FEATURE_DISABLED");
        assertThat(error.path("status").asInt()).isEqualTo(503);
        assertThat(error.path("title").asString()).isEqualTo("Service Unavailable");
        assertThat(error.path("detail").asString()).isEqualTo("Temporarily unavailable");
        assertThat(result.getResponseBody()).doesNotContain("route.");
    }

    @Test
    @EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#servesTenants",
            disabledReason = "A tenant flag override needs a caller with a tenant: a service without tenancy has none")
    @DisplayName("a route's flag switched off for one tenant only (tenant.beta.<flag>=false): alpha answers, beta is 503 FEATURE_DISABLED")
    void routeFlagOffForOneTenantOnly() {
        // What the flags server serves (the service's group, the shared property store), read the way the
        // refresher reads it: FlagDocument.forService, never a hand-built snapshot.
        String group = """
                [{"uid":"%s","enable":true,"description":null,"group":"%s","permissions":[],
                  "flippingStrategy":null,"customProperties":{}}]
                """.formatted(flagOf(RELEASED), service);
        String properties = """
                [{"name":"tenant.beta.%s","type":"org.ff4j.property.PropertyString","value":"false",
                  "fixedValues":["false","true"]}]
                """.formatted(flagOf(RELEASED));
        flagEngine.replace(FlagDocument.forService(service, group, properties));

        EntityExchangeResult<String> alpha = get(RELEASED, TestJwts.tenantToken("u1", "alpha", "organization", "KIT-A"));
        EntityExchangeResult<String> beta = get(RELEASED, TestJwts.tenantToken("u1", "beta", "organization", "KIT-A"));

        assertThat(alpha.getStatus().value()).isEqualTo(200);
        assertThat(alpha.getResponseBody()).isEqualTo("released");
        assertThat(beta.getStatus().value()).isEqualTo(503);
        assertThat(error(beta).path("code").asString()).isEqualTo("FEATURE_DISABLED");
    }

    @Test
    @DisplayName("a switched-off route that takes a page is 503 FEATURE_DISABLED even with a size above the cap: the gate runs first")
    void flagOffWinsOverPageSizeCap() {
        assertThat(get(RELEASED_PAGED + "?size=500", patient("u1")).getStatus().value()).as("switched on").isEqualTo(400);

        flags(new Feature(flagOf(RELEASED_PAGED), false));
        EntityExchangeResult<String> result = get(RELEASED_PAGED + "?size=500", patient("u1"));

        assertThat(result.getStatus().value()).isEqualTo(503);
        assertThat(error(result).path("code").asString()).isEqualTo("FEATURE_DISABLED");
    }

    @Test
    @DisplayName("an @Unreleased route with no flag answers exactly like a route that does not exist")
    void unreleasedWithoutFlagIs404LikeMissingRoute() {
        EntityExchangeResult<String> missing = get(MISSING, patient("u1"));

        assertThat(missing.getStatus().value()).as("a route that does not exist").isEqualTo(404);
        assertThat(error(missing).path("code").asString()).isEqualTo("HTTP_404");
        assertSameAnswer(get(UNRELEASED, patient("u1")), missing, UNRELEASED);
    }

    @Test
    @DisplayName("an @Unreleased route whose flag is on answers")
    void unreleasedWithFlagOnAnswers() {
        flags(new Feature(flagOf(UNRELEASED), true));

        EntityExchangeResult<String> result = get(UNRELEASED, patient("u1"));

        assertThat(result.getStatus().value()).isEqualTo(200);
        assertThat(result.getResponseBody()).isEqualTo("unreleased");
    }

    @Test
    @DisplayName("an @Unreleased route without a token is 401, like a route that does not exist: security runs first")
    void unreleasedWithoutTokenIs401() {
        EntityExchangeResult<String> missing = get(MISSING, null);

        assertThat(missing.getStatus().value()).isEqualTo(401);
        assertThat(error(missing).path("code").asString()).isEqualTo("AUTH_REQUIRED");
        assertSameAnswer(get(UNRELEASED, null), missing, UNRELEASED);
    }

    @Test
    @DisplayName("an @Unreleased route with another role's token is 403, like a route that does not exist")
    void wrongRoleOnUnreleasedIs403LikeMissing() {
        String doctor = TestJwts.token("d1", "KIT-B");
        EntityExchangeResult<String> missing = get(MISSING, doctor);

        assertThat(missing.getStatus().value()).isEqualTo(403);
        assertThat(error(missing).path("code").asString()).isEqualTo("AUTH_FORBIDDEN");
        assertSameAnswer(get(UNRELEASED, doctor), missing, UNRELEASED);
    }

    @Test
    @DisplayName("OPTIONS on an @Unreleased route answers like OPTIONS on a route that does not exist")
    void optionsOnUnreleasedLikeMissing() {
        assertSameAnswer(send(HttpMethod.OPTIONS, UNRELEASED, patient("u1"), null),
                send(HttpMethod.OPTIONS, MISSING, patient("u1"), null), UNRELEASED);
    }

    @Test
    @DisplayName("a method the @Unreleased route does not take answers like it does on a route that does not exist")
    void wrongMethodOnUnreleasedLikeMissing() {
        assertSameAnswer(send(HttpMethod.DELETE, UNRELEASED, patient("u1"), null),
                send(HttpMethod.DELETE, MISSING, patient("u1"), null), UNRELEASED);
    }

    @Test
    @DisplayName("405's Allow names only released methods; an unreleased POST is 405 like a POST that does not exist")
    void allowHeaderOmitsUnreleasedMethod() {
        EntityExchangeResult<String> delete = send(HttpMethod.DELETE, MIXED, patient("u1"), null);
        EntityExchangeResult<String> getOnlyDelete = send(HttpMethod.DELETE, RELEASED, patient("u1"), null);

        assertThat(delete.getStatus().value()).isEqualTo(405);
        assertThat(error(delete).path("code").asString()).isEqualTo("HTTP_405");
        assertThat(allowOf(delete)).contains("GET").doesNotContain("POST")
                .isEqualTo(allowOf(getOnlyDelete));

        EntityExchangeResult<String> post = send(HttpMethod.POST, MIXED, patient("u1"), null);
        EntityExchangeResult<String> absentPost = send(HttpMethod.POST, RELEASED, patient("u1"), null);
        assertThat(absentPost.getStatus().value()).as("a POST that does not exist").isEqualTo(405);
        assertSameAnswer(post, absentPost, MIXED);

        flags(new Feature("route.POST." + MIXED, true));
        assertThat(allowOf(send(HttpMethod.DELETE, MIXED, patient("u1"), null))).contains("GET", "POST");
        assertThat(send(HttpMethod.POST, MIXED, patient("u1"), null).getResponseBody()).isEqualTo("mixed-post");
    }

    @Test
    @DisplayName("HEAD follows the GET route's flag: switched off is 503, unreleased is missing, on answers")
    void headFollowsGetFlag() {
        flags(new Feature(flagOf(RELEASED), false));
        assertThat(send(HttpMethod.HEAD, RELEASED, patient("u1"), null).getStatus().value()).isEqualTo(503);

        noFlags();
        assertSameAnswer(send(HttpMethod.HEAD, UNRELEASED, patient("u1"), null),
                send(HttpMethod.HEAD, MISSING, patient("u1"), null), UNRELEASED);

        flags(new Feature(flagOf(UNRELEASED), true));
        assertThat(send(HttpMethod.HEAD, UNRELEASED, patient("u1"), null).getStatus().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("the open API docs never list an unreleased operation; a released one on the same path stays")
    void unreleasedOperationsAreAbsentFromApiDocs() {
        flags(new Feature(flagOf(UNRELEASED), true));
        String body = webTestClient.get().uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        JsonNode paths = JSON.readTree(body).path("paths");
        assertThat(paths.has(RELEASED)).as("a released route").isTrue();
        assertThat(paths.path(MIXED).has("get")).as("the released GET on the mixed path").isTrue();
        assertThat(paths.path(MIXED).has("post")).as("the unreleased POST on the mixed path").isFalse();
        assertThat(paths.has(UNRELEASED)).as("an unreleased route, even with its flag on").isFalse();
        assertThat(paths.has(UNRELEASED_ITEM)).as("an unreleased route with a path variable").isFalse();
        assertThat(paths.has(FN_RELEASED)).as("a released functional route").isTrue();
        assertThat(paths.has(FN_UNRELEASED)).as("an unreleased functional route").isFalse();
        assertThat(paths.has(FN_GROUP + "/one")).as("a route of an unreleased functional group").isFalse();
        assertThat(paths.has(FN_REGEX_DOC)).as("an unreleased functional route documented without its regex").isFalse();
        assertThat(paths.has(RELEASED_BODY)).as("a released route with a body").isTrue();
        JsonNode schemas = JSON.readTree(body).path("components").path("schemas");
        assertThat(schemas.has("ReleasedBody")).as("a released operation's schema").isTrue();
        assertThat(schemas.has("UnreleasedBody")).as("a schema only an unreleased operation used").isFalse();
        assertThat(body).doesNotContain("x-elioo").doesNotContain("unreleased-only").doesNotContain("codeName");
    }

    @Test
    @DisplayName("an @Unreleased route whose flag whitelists u1: on for u1, like a missing route for u2")
    void unreleasedWhitelistTargetsCaller() {
        flags(new Feature(flagOf(UNRELEASED), true, null, null, null, new WhiteListStrategy("u1")));

        assertThat(get(UNRELEASED, patient("u1")).getResponseBody()).isEqualTo("unreleased");
        assertSameAnswer(get(UNRELEASED, patient("u2")), get(MISSING, patient("u2")), UNRELEASED);
    }

    @Test
    @DisplayName("HEAD on a route that takes any method follows its GET flag too")
    void headOnAnyMethodRouteFollowsGetFlag() {
        assertThat(send(HttpMethod.HEAD, ANY_METHOD, patient("u1"), null).getStatus().value()).isEqualTo(200);

        flags(new Feature(flagOf(ANY_METHOD), false));

        assertThat(send(HttpMethod.HEAD, ANY_METHOD, patient("u1"), null).getStatus().value()).isEqualTo(503);
        assertThat(get(ANY_METHOD, patient("u1")).getStatus().value()).isEqualTo(503);
        assertThat(send(HttpMethod.POST, ANY_METHOD, patient("u1"), null).getResponseBody()).isEqualTo("any");
    }

    @Test
    @DisplayName("a flag's permission never widens access: a kit-a caller on a kit-b route stays 403; it only narrows")
    void flagPermissionNeverWidensAccess() {
        flags(new Feature(flagOf(DOCTOR_ROUTE), true, null, null, List.of("KIT-A")));

        EntityExchangeResult<String> patient = get(DOCTOR_ROUTE, patient("u1"));
        EntityExchangeResult<String> doctor = get(DOCTOR_ROUTE, TestJwts.token("d1", "KIT-B"));

        assertThat(patient.getStatus().value()).isEqualTo(403);
        assertThat(error(patient).path("code").asString()).isEqualTo("AUTH_FORBIDDEN");
        assertThat(doctor.getStatus().value()).as("the flag is off for a caller without its permission").isEqualTo(503);
    }

    @Test
    @DisplayName("a whitelist targets the caller: on for u1, 503 for u2")
    void whitelistTargetsCaller() {
        flags(new Feature(flagOf(RELEASED), true, null, null, null, new WhiteListStrategy("u1")));

        assertThat(get(RELEASED, patient("u1")).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> other = get(RELEASED, patient("u2"));
        assertThat(other.getStatus().value()).isEqualTo(503);
        assertThat(error(other).path("code").asString()).isEqualTo("FEATURE_DISABLED");
    }

    @Test
    @DisplayName("a switched-off route logs one WARN (flag, pattern, trace id, no request value); an unreleased one logs what a missing route logs")
    void disabledLogsOneWarnUnreleasedLogsLikeMissing(CapturedOutput output) {
        String unreleasedTrace = TestTraceparents.newTraceId();
        String missingTrace = TestTraceparents.newTraceId();
        String disabledTrace = TestTraceparents.newTraceId();
        flags(new Feature(flagOf(RELEASED), false));

        assertThat(send(HttpMethod.GET, BASE + "/items/01712345678?mobile=01799999999", patient("u1"), unreleasedTrace)
                .getStatus().value()).isEqualTo(404);
        assertThat(send(HttpMethod.GET, MISSING + "/01712345678?mobile=01799999999", patient("u1"), missingTrace)
                .getStatus().value()).isEqualTo(404);
        assertThat(send(HttpMethod.GET, RELEASED + "?mobile=01799999999", patient("u1"), disabledTrace)
                .getStatus().value()).isEqualTo(503);

        List<JsonNode> lines = LogLines.json(output);
        assertThat(warnings(lines, unreleasedTrace, BASE + "/items/01712345678")).as("an unreleased route's warnings")
                .isNotEmpty()
                .isEqualTo(warnings(lines, missingTrace, MISSING + "/01712345678"));
        assertThat(lines.stream().filter(line -> unreleasedTrace.equals(line.path("Trace-Id").asString())))
                .noneMatch(line -> line.path("message").asString().startsWith("Route refused"));

        List<JsonNode> disabled = lines.stream()
                .filter(line -> disabledTrace.equals(line.path("Trace-Id").asString()))
                .filter(line -> !"INFO".equals(line.path("level").asString()) && !"DEBUG".equals(line.path("level").asString()))
                .toList();
        assertThat(disabled).as("a switched-off route's warnings and errors").singleElement().satisfies(line -> {
            assertThat(line.path("level").asString()).isEqualTo("WARN");
            assertThat(line.path("message").asString())
                    .startsWith("Route refused")
                    .contains("decision=DISABLED")
                    .contains("flag=" + flagOf(RELEASED))
                    .contains("pattern=" + RELEASED)
                    .contains("traceId=" + disabledTrace)
                    .doesNotContain("01799999999");
        });
    }

    @Test
    @DisplayName("functional routes are gated: the Unreleased route attribute, on a route or a nested group, and a switched-off route")
    void functionalRouteIsGated() {
        assertThat(get(FN_RELEASED, patient("u1")).getResponseBody()).isEqualTo("fn-released");
        EntityExchangeResult<String> missing = get(MISSING, patient("u1"));
        assertSameAnswer(get(FN_UNRELEASED, patient("u1")), missing, FN_UNRELEASED);
        assertSameAnswer(get(FN_GROUP + "/one", patient("u1")), missing, FN_GROUP + "/one");

        flags(new Feature(flagOf(FN_RELEASED), false), new Feature(flagOf(FN_UNRELEASED), true),
                new Feature(flagOf(FN_GROUP + "/one"), true));

        EntityExchangeResult<String> switchedOff = get(FN_RELEASED, patient("u1"));
        assertThat(switchedOff.getStatus().value()).isEqualTo(503);
        assertThat(error(switchedOff).path("code").asString()).isEqualTo("FEATURE_DISABLED");
        assertThat(switchedOff.getResponseBody()).doesNotContain("route.");
        assertThat(get(FN_UNRELEASED, patient("u1")).getResponseBody()).isEqualTo("fn-unreleased");
        assertThat(get(FN_GROUP + "/one", patient("u1")).getResponseBody()).isEqualTo("fn-one");
    }

    @Test
    @DisplayName("with a CORS policy, a preflight to an unreleased functional route answers like one to a route that does not exist")
    void preflightToUnreleasedFunctionalRouteLikeMissing() {
        assertSameAnswer(preflight(PUBLIC_FN_UNRELEASED), preflight(PUBLIC_MISSING), PUBLIC_FN_UNRELEASED);
        flags(new Feature(flagOf(PUBLIC_FN_UNRELEASED), true));
        assertThat(preflight(PUBLIC_FN_UNRELEASED).getResponseHeaders().getAccessControlAllowOrigin())
                .as("the CORS policy answers a released route's preflight").isEqualTo(ALLOWED_ORIGIN);
        flags();
        assertSameAnswer(get(FN_REGEX.replace("{id:[0-9]{2,4}}", "123"), patient("u1")), get(MISSING, patient("u1")),
                BASE + "/fn/regex/123");
    }

    @Test
    @DisplayName("with a CORS policy, a preflight to a switched-off route is answered as usual, controller or functional")
    void preflightToSwitchedOffAnsweredAsUsual() {
        for (String route : List.of(PUBLIC_RELEASED, PUBLIC_FN_RELEASED)) {
            flags();
            EntityExchangeResult<String> released = preflight(route);
            assertThat(released.getStatus().value()).as("%s released", route).isEqualTo(200);
            assertThat(released.getResponseHeaders().getAccessControlAllowOrigin()).isEqualTo(ALLOWED_ORIGIN);

            flags(new Feature(flagOf(route), false));
            assertThat(get(route, null).getStatus().value()).as("%s is switched off", route).isEqualTo(503);
            assertSameAnswer(preflight(route), released, route);
        }
    }

    private EntityExchangeResult<String> preflight(String uri) {
        return webTestClient.options().uri(uri)
                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    /** A request's WARN and ERROR lines as level, logger and message, its own path written as {@code <path>}. */
    private static List<String> warnings(List<JsonNode> lines, String traceId, String path) {
        return lines.stream()
                .filter(line -> traceId.equals(line.path("Trace-Id").asString()))
                .filter(line -> !"INFO".equals(line.path("level").asString()) && !"DEBUG".equals(line.path("level").asString()))
                .map(line -> line.path("level").asString() + " " + line.path("logger_name").asString() + " "
                        + line.path("message").asString().replace(path, "<path>"))
                .toList();
    }
}
