package com.elioo.appointment.integration.telemetry;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.filters.UserIdBaggage;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.LogLines;
import com.elioo.appointment.integration.TestTraceparents;
import com.elioo.appointment.integration.security.TestJwts;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/**
 * What a request carries to the next service (GUIDE §7, accepted: P42), proved against a stand-in
 * downstream (WireMock) called through Boot's {@link WebClient.Builder}: the caller's trace
 * continues in {@code traceparent} with the caller's sampling decision (Review Focus 4), the token's
 * subject travels as {@code userId} baggage, and neither {@code trace-id} nor {@code client-request-id}
 * goes downstream. A caller's baggage that claims another {@code userId} loses to the token, with
 * one WARN that names neither value, and baggage alone never authenticates (Review Focus 3). Neither
 * a forged {@code baggage} nor a plain {@code userId} header (Boot reads and sends a remote field
 * under its own name too) reaches a line or the downstream, with or without a token. The servlet
 * stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Trace and userId propagation downstream")
@ExtendWith(OutputCaptureExtension.class)
@Import(PropagationIntegrationTest.Routes.class)
class PropagationIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(PropagationIntegrationTest.class);
    /** The captured output spans the class's earlier tests too: markers keep each test to its own lines. */
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final String OUTBOUND = "/api/v1/test/kit-a/outbound";
    /** The same handler on a public route: no token, so nothing replaces a caller's userId. */
    private static final String PUBLIC_OUTBOUND = "/api/v1/test/public/outbound";
    private static final String DOWNSTREAM_PATH = "/downstream";

    /** The stand-in downstream service. Never stopped: the cached context's client points at it. */
    static final WireMockServer DOWNSTREAM =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    static {
        DOWNSTREAM.start();
    }

    /** A handler that logs one line and calls the downstream through Boot's client builder. */
    @TestConfiguration
    static class Routes {

        @Bean
        RouterFunction<ServerResponse> outboundRoute(WebClient.Builder builder) {
            WebClient downstream = builder.baseUrl("http://localhost:" + DOWNSTREAM.port()).build();
            HandlerFunction<ServerResponse> outbound = request -> Mono.just(request.queryParam("marker").orElse("none"))
                    .doOnNext(marker -> log.info("outbound marker={}", marker))
                    .flatMap(marker -> downstream.get().uri(DOWNSTREAM_PATH).retrieve().toBodilessEntity()
                            .then(ServerResponse.ok().bodyValue(marker)));
            return route()
                    .GET(OUTBOUND, outbound)
                    .GET(PUBLIC_OUTBOUND, outbound)
                    .build();
        }
    }

    @BeforeEach
    void downstreamAnswers() {
        DOWNSTREAM.resetAll();
        DOWNSTREAM.stubFor(get(urlEqualTo(DOWNSTREAM_PATH)).willReturn(aResponse().withStatus(200)));
    }

    /** One call to the outbound route as subject (no token when null), continuing trace traceId. */
    private void call(String subject, String traceId, boolean sampled, String marker, HttpStatus expected,
                      Consumer<HttpHeaders> callerHeaders) {
        call(OUTBOUND, subject, traceId, sampled, marker, expected, callerHeaders);
    }

    private void call(String path, String subject, String traceId, boolean sampled, String marker, HttpStatus expected,
                      Consumer<HttpHeaders> callerHeaders) {
        call(path, subject, new String[] {"KIT-A"}, traceId, sampled, marker, expected, callerHeaders);
    }

    /** The same call with the token's roles chosen: a service token carries the service role beside its route role. */
    private void call(String path, String subject, String[] roles, String traceId, boolean sampled, String marker,
                      HttpStatus expected, Consumer<HttpHeaders> callerHeaders) {
        webTestClient.get().uri(path + "?marker=" + marker)
                .headers(headers -> {
                    if (subject != null) {
                        headers.setBearerAuth(TestJwts.token(subject, roles));
                    }
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, sampled));
                    callerHeaders.accept(headers);
                })
                .exchange()
                .expectStatus().isEqualTo(expected);
    }

    private static LoggedRequest downstreamCall() {
        List<LoggedRequest> calls = DOWNSTREAM.findAll(getRequestedFor(urlEqualTo(DOWNSTREAM_PATH)));
        assertThat(calls).as("calls to the downstream").hasSize(1);
        return calls.getFirst();
    }

    private static List<JsonNode> warnings(List<JsonNode> lines) {
        return lines.stream().filter(line -> UserIdBaggage.WARNING.equals(line.path("message").asString())).toList();
    }

    @Test
    @DisplayName("the outbound call carries the caller's traceparent and userId baggage, and no trace-id or client-request-id")
    void outboundCallCarriesTraceparentAndUserIdBaggage() {
        String traceId = TestTraceparents.newTraceId();

        call("u1", traceId, true, "m-out-" + RUN, HttpStatus.OK, headers -> {
            headers.set(HeaderNames.TRACE_ID, "legacy-1");
            headers.set(HeaderNames.CLIENT_REQUEST_ID, "cr-1");
        });

        LoggedRequest sent = downstreamCall();
        assertThat(sent.getHeader(HeaderNames.TRACEPARENT)).matches("00-" + traceId + "-[0-9a-f]{16}-01");
        assertThat(sent.getHeader(HeaderNames.BAGGAGE)).contains("userId=u1");
        assertThat(sent.containsHeader(HeaderNames.TRACE_ID)).as("a trace-id header downstream").isFalse();
        assertThat(sent.containsHeader(HeaderNames.CLIENT_REQUEST_ID)).as("a client-request-id header downstream").isFalse();
    }

    @Test
    @DisplayName("an unsampled parent (flags 00) stays unsampled downstream, in the same trace (Review Focus 4)")
    void unsampledParentStaysUnsampledDownstream() {
        String traceId = TestTraceparents.newTraceId();

        call("u1", traceId, false, "m-unsampled-" + RUN, HttpStatus.OK, headers -> { });

        assertThat(downstreamCall().getHeader(HeaderNames.TRACEPARENT)).matches("00-" + traceId + "-[0-9a-f]{16}-00");
    }

    @Test
    @DisplayName("the token wins over a caller's baggage: logged and sent downstream, with one WARN naming neither value (Review Focus 3)")
    void tokenWinsOverBaggage(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        String marker = "m-wins-" + RUN;

        call("u1", traceId, true, marker, HttpStatus.OK, headers -> headers.set(HeaderNames.BAGGAGE, "userId=other"));

        assertThat(LogLines.withMessage(output, "outbound marker=" + marker)).singleElement()
                .satisfies(line -> assertThat(line.path("userId").asString()).isEqualTo("u1"));
        String baggage = downstreamCall().getHeader(HeaderNames.BAGGAGE);
        assertThat(baggage).contains("userId=u1").doesNotContain("other");
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, warning, handler and response lines").hasSizeGreaterThanOrEqualTo(4);
        assertThat(warnings(lines)).singleElement()
                .satisfies(line -> assertThat(line.path("level").asString()).isEqualTo("WARN"));
        assertThat(lines).allSatisfy(line -> {
            assertThat(line.path("message").asString()).doesNotContain("other");
            assertThat(line.path("userId").asString("u1")).as("userId on %s", line.path("message").asString()).isEqualTo("u1");
        });
    }

    @Test
    @DisplayName("a caller's baggage with the token's own userId logs no warning")
    void matchingBaggageLogsNoWarning(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();

        call("u1", traceId, true, "m-match-" + RUN, HttpStatus.OK, headers -> headers.set(HeaderNames.BAGGAGE, "userId=u1"));

        assertThat(downstreamCall().getHeader(HeaderNames.BAGGAGE)).contains("userId=u1");
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        assertThat(warnings(lines)).isEmpty();
    }

    @Test
    @DisplayName("baggage never authenticates: userId baggage without a token is 401, and nothing goes downstream (Review Focus 3)")
    void baggageNeverAuthenticates(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();

        call(null, traceId, true, "m-anon-" + RUN, HttpStatus.UNAUTHORIZED,
                headers -> headers.set(HeaderNames.BAGGAGE, "userId=u1"));

        assertThat(DOWNSTREAM.findAll(getRequestedFor(urlEqualTo(DOWNSTREAM_PATH)))).isEmpty();
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request and response lines (an empty list would pass for the wrong reason)").hasSizeGreaterThanOrEqualTo(2);
        assertThat(lines).allSatisfy(line -> assertThat(line.path("userId").isMissingNode())
                .as("userId on %s", line.path("message").asString()).isTrue());
    }

    @Test
    @DisplayName("a public route (no token) drops a caller's userId baggage and plain userId header: on no line, and not downstream")
    void publicRouteNeverPassesOnACallersUserId(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        String forged = "forged-" + RUN;

        call(PUBLIC_OUTBOUND, null, traceId, true, "m-public-" + RUN, HttpStatus.OK, headers -> {
            headers.set(HeaderNames.BAGGAGE, MDCKeys.USER_ID + "=" + forged);
            headers.set(MDCKeys.USER_ID, forged);
        });

        LoggedRequest sent = downstreamCall();
        assertThat(sent.containsHeader(MDCKeys.USER_ID)).as("a userId header downstream").isFalse();
        assertThat(sent.containsHeader(HeaderNames.BAGGAGE) ? sent.getHeader(HeaderNames.BAGGAGE) : "")
                .as("the downstream baggage").doesNotContain(MDCKeys.USER_ID);
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        assertThat(lines).allSatisfy(line -> assertThat(line.path(MDCKeys.USER_ID).isMissingNode())
                .as("userId on %s", line.path("message").asString()).isTrue());
        assertThat(output.getOut()).doesNotContain(forged);
    }

    @Test
    @DisplayName("a plain userId header loses to the token: the subject is logged and sent downstream, header and baggage")
    void plainUserIdHeaderLosesToTheToken(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        String other = "other-" + RUN;

        call("u1", traceId, true, "m-plain-" + RUN, HttpStatus.OK, headers -> headers.set(MDCKeys.USER_ID, other));

        LoggedRequest sent = downstreamCall();
        assertThat(sent.getHeader(MDCKeys.USER_ID)).as("the downstream userId header").isEqualTo("u1");
        assertThat(sent.getHeader(HeaderNames.BAGGAGE)).contains("userId=u1").doesNotContain("other");
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        assertThat(lines).allSatisfy(line -> assertThat(line.path(MDCKeys.USER_ID).asString("u1"))
                .as("userId on %s", line.path("message").asString()).isEqualTo("u1"));
        assertThat(output.getOut()).doesNotContain(other);
    }

    @Test
    @DisplayName("a service token keeps the userId baggage it was sent: logged and sent downstream, with no warning (P42)")
    void serviceTokenKeepsUserBaggage(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        String marker = "m-service-" + RUN;

        // a service token carries no tenant (P51, R5): it reaches platform routes only, so the route is the public one
        call(PUBLIC_OUTBOUND, "svc-1", new String[] {"internal-service"}, traceId, true, marker, HttpStatus.OK,
                headers -> headers.set(HeaderNames.BAGGAGE, "userId=u-1"));

        assertThat(LogLines.withMessage(output, "outbound marker=" + marker)).singleElement()
                .satisfies(line -> assertThat(line.path("userId").asString()).isEqualTo("u-1"));
        assertThat(downstreamCall().getHeader(HeaderNames.BAGGAGE)).contains("userId=u-1").doesNotContain("svc-1");
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        assertThat(warnings(lines)).isEmpty();
        assertThat(lines).allSatisfy(line -> assertThat(line.path("userId").asString("u-1"))
                .as("userId on %s", line.path("message").asString()).isEqualTo("u-1"));
    }

    @Test
    @DisplayName("a user token still wins over the baggage: its subject is logged and sent, with one WARN (P42)")
    void userTokenStillWins(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        String marker = "m-user-" + RUN;

        call("u-2", traceId, true, marker, HttpStatus.OK, headers -> headers.set(HeaderNames.BAGGAGE, "userId=u-1"));

        assertThat(LogLines.withMessage(output, "outbound marker=" + marker)).singleElement()
                .satisfies(line -> assertThat(line.path("userId").asString()).isEqualTo("u-2"));
        assertThat(downstreamCall().getHeader(HeaderNames.BAGGAGE)).contains("userId=u-2").doesNotContain("u-1");
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(warnings(lines)).singleElement()
                .satisfies(line -> assertThat(line.path("level").asString()).isEqualTo("WARN"));
        assertThat(lines).allSatisfy(line -> assertThat(line.path("userId").asString("u-2"))
                .as("userId on %s", line.path("message").asString()).isEqualTo("u-2"));
    }

    @Test
    @DisplayName("no token on a public route: a caller's userId baggage is on no line and not sent downstream (P42)")
    void publicRouteDropsBaggage(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();

        call(PUBLIC_OUTBOUND, null, traceId, true, "m-drop-" + RUN, HttpStatus.OK,
                headers -> headers.set(HeaderNames.BAGGAGE, "userId=u-1"));

        assertThat(downstreamCall().containsHeader(HeaderNames.BAGGAGE) ? downstreamCall().getHeader(HeaderNames.BAGGAGE) : "")
                .as("the downstream baggage").doesNotContain(MDCKeys.USER_ID);
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request, handler and response lines").hasSizeGreaterThanOrEqualTo(3);
        assertThat(lines).allSatisfy(line -> assertThat(line.path(MDCKeys.USER_ID).isMissingNode())
                .as("userId on %s", line.path("message").asString()).isTrue());
    }
}
