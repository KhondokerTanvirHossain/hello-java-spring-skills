package com.elioo.appointment.integration.security;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.LogLines;
import com.elioo.appointment.integration.TestTraceparents;
import com.elioo.appointment.integration.telemetry.RecordingSpans;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.SpanData;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/**
 * The tenant a verified token names (P51), with tenancy on: it is the {@code Caller}'s
 * tenant, on every log line after authentication, on the server span as {@code tenant.id} and in the
 * outbound baggage as {@code tenantId}. It comes from the token only: a caller's header or baggage
 * never names it. The baggage fields are the tenancy layer's own settings ({@code tenancy.properties}),
 * repeated here because this test lives in the base kit. The servlet
 * stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Caller tenant")
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
    "elioo.tenancy.enabled=true",
    "management.tracing.baggage.remote-fields=userId,tenantId",
    "management.tracing.baggage.correlation.fields=userId,tenantId"
})
@Import({WhoAmIRoute.class, CallerTenantIntegrationTest.Routes.class, RecordingSpans.Config.class})
class CallerTenantIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(CallerTenantIntegrationTest.class);
    /** The captured output spans the class's earlier tests too: markers keep each test to its own lines. */
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final String OUTBOUND = "/api/v1/test/kit-a/tenant-outbound";
    /** The same handler on a public route: no token, so nothing replaces a caller's tenantId. */
    private static final String PUBLIC_OUTBOUND = "/api/v1/test/public/tenant-outbound";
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
        RouterFunction<ServerResponse> tenantOutboundRoute(WebClient.Builder builder) {
            WebClient downstream = builder.baseUrl("http://localhost:" + DOWNSTREAM.port()).build();
            HandlerFunction<ServerResponse> outbound = request -> Mono.just(request.queryParam("marker").orElse("none"))
                    .doOnNext(marker -> log.info("outbound marker={}", marker))
                    .flatMap(marker -> downstream.get().uri(DOWNSTREAM_PATH).retrieve().toBodilessEntity()
                            .then(ServerResponse.ok().bodyValue(marker)));
            return route().GET(OUTBOUND, outbound).GET(PUBLIC_OUTBOUND, outbound).build();
        }
    }

    @Autowired
    private RecordingSpans.Recorder spans;

    @BeforeEach
    void downstreamAnswers() {
        DOWNSTREAM.resetAll();
        DOWNSTREAM.stubFor(get(urlEqualTo(DOWNSTREAM_PATH)).willReturn(aResponse().withStatus(200)));
    }

    /** One call to the outbound route with an alpha token, continuing trace traceId. */
    private void callOutbound(String traceId, String marker, Consumer<HttpHeaders> callerHeaders) {
        webTestClient.get().uri(OUTBOUND + "?marker=" + marker)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forTenant("user-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                    callerHeaders.accept(headers);
                })
                .exchange()
                .expectStatus().isOk();
    }

    private static LoggedRequest downstreamCall() {
        List<LoggedRequest> calls = DOWNSTREAM.findAll(getRequestedFor(urlEqualTo(DOWNSTREAM_PATH)));
        assertThat(calls).as("calls to the downstream").hasSize(1);
        return calls.getFirst();
    }

    @Test
    @DisplayName("the tenant the token names is the caller's tenant")
    void tenantClaimReachesCallerWhenTenancyOn() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.forTenant("user-a", "alpha", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.userId").isEqualTo("user-a")
                .jsonPath("$.tenantId").isEqualTo("alpha");
    }

    @Test
    @DisplayName("a token that names no tenant, or a malformed one, makes a caller with none")
    void noTenantClaimIsNoTenant() {
        // the public route: a tenant route refuses a caller with no tenant (P51), and this test is about the caller
        webTestClient.get().uri(WhoAmIRoute.PUBLIC_WHOAMI_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.untenanted("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenantId").doesNotExist();
        webTestClient.get().uri(WhoAmIRoute.PUBLIC_WHOAMI_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.forTenant("user-a", "../x", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenantId").doesNotExist();
    }

    @Test
    @DisplayName("every log line after authentication carries the tenant, and none before it does")
    void tenantIdIsOnEveryLogLineAfterAuthentication(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        String marker = "m-lines-" + RUN;

        callOutbound(traceId, marker, headers -> { });

        // the response line is written after the client has its answer, so it may not be captured yet: the handler line, written before it, is the one to wait for
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(LogLines.withMessage(output, "outbound marker=" + marker)).as("the handler line").hasSize(1));
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(LogLines.withMessage(output, "outbound marker=" + marker)).singleElement()
                .satisfies(line -> assertThat(line.path(MDCKeys.TENANT_ID).asString()).isEqualTo("alpha"));
        assertThat(lines).as("request and handler lines").hasSizeGreaterThanOrEqualTo(2);
        assertThat(lines).allSatisfy(line -> {
            boolean afterAuthentication = !line.path(MDCKeys.USER_ID).isMissingNode();
            assertThat(line.path(MDCKeys.TENANT_ID).asString("alpha"))
                    .as("tenantId on %s", line.path("message").asString()).isEqualTo("alpha");
            assertThat(!line.path(MDCKeys.TENANT_ID).isMissingNode()).as("tenantId present on %s", line.path("message").asString())
                    .isEqualTo(afterAuthentication);
        });
    }

    @Test
    @DisplayName("the server span carries tenant.id")
    void spanCarriesTenantIdAttribute() {
        String traceId = TestTraceparents.newTraceId();

        callOutbound(traceId, "m-span-" + RUN, headers -> { });

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            List<SpanData> server = spans.ofTrace(traceId).stream().filter(span -> span.getKind() == SpanKind.SERVER).toList();
            assertThat(server).as("finished server spans of the trace").isNotEmpty();
            assertThat(server).allSatisfy(span ->
                    assertThat(span.getAttributes().get(AttributeKey.stringKey("tenant.id"))).isEqualTo("alpha"));
        });
    }

    @Test
    @DisplayName("the outbound call carries the tenant as baggage")
    void outboundBaggageCarriesTenantId() {
        callOutbound(TestTraceparents.newTraceId(), "m-out-" + RUN, headers -> { });

        assertThat(downstreamCall().getHeader(HeaderNames.BAGGAGE)).contains("tenantId=alpha").contains("userId=user-a");
    }

    @Test
    @DisplayName("a caller's tenant header or baggage is ignored: the token's tenant is the caller's, and the one logged and sent on")
    void callerTenantHeaderIsIgnored(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        String marker = "m-forged-" + RUN;

        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forTenant("user-a", "alpha", "KIT-A"));
                    headers.set("X-Tenant", "beta");
                    headers.set(HeaderNames.BAGGAGE, "tenantId=beta");
                    headers.set(MDCKeys.TENANT_ID, "beta");
                })
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenantId").isEqualTo("alpha");
        callOutbound(traceId, marker, headers -> {
            headers.set("X-Tenant", "beta");
            headers.set(HeaderNames.BAGGAGE, "tenantId=beta");
            headers.set(MDCKeys.TENANT_ID, "beta");
        });

        // the response line is written after the client has its answer, so it may not be captured yet: the handler line, written before it, is the one to wait for
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(LogLines.withMessage(output, "outbound marker=" + marker)).as("the handler line").hasSize(1));
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("the handler line, carrying the token's tenant, is among the lines read").anyMatch(line ->
                ("outbound marker=" + marker).equals(line.path("message").asString())
                        && "alpha".equals(line.path(MDCKeys.TENANT_ID).asString()));
        assertThat(lines).allSatisfy(line -> assertThat(line.path(MDCKeys.TENANT_ID).asString("alpha"))
                .as("tenantId on %s", line.path("message").asString()).isEqualTo("alpha"));
        LoggedRequest sent = downstreamCall();
        assertThat(sent.getHeader(HeaderNames.BAGGAGE)).contains("tenantId=alpha").doesNotContain("beta");
        assertThat(sent.getHeader(MDCKeys.TENANT_ID)).as("the downstream tenantId header").isEqualTo("alpha");
    }

    @Test
    @DisplayName("a caller's tenant baggage or header is dropped when the token names no tenant: on no line, and not sent downstream")
    void callerTenantIsDroppedWhenTheTokenNamesNone(CapturedOutput output) {
        String forged = "beta";
        // the public route, with a token that names no tenant and with none: a tenant route refuses a caller with no tenant (P51)
        for (boolean withToken : new boolean[] {true, false}) {
            String path = PUBLIC_OUTBOUND + (withToken ? "?token=yes" : "?token=no");
            DOWNSTREAM.resetRequests();
            String traceId = TestTraceparents.newTraceId();

            webTestClient.get().uri(path + "&marker=m-none-" + RUN)
                    .headers(headers -> {
                        if (withToken) {
                            headers.setBearerAuth(TestJwts.untenanted("user-a", "KIT-A"));
                        }
                        headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                        headers.set(HeaderNames.BAGGAGE, "tenantId=" + forged);
                        headers.set(MDCKeys.TENANT_ID, forged);
                    })
                    .exchange()
                    .expectStatus().isOk();

            List<JsonNode> lines = LogLines.withTraceId(output, traceId);
            // the response line is written after the client has its answer, so it may not be captured yet
            assertThat(lines).as("%s: request and handler lines (an empty list would pass for the wrong reason)", path)
                    .hasSizeGreaterThanOrEqualTo(2);
            assertThat(lines).allSatisfy(line -> assertThat(line.path(MDCKeys.TENANT_ID).isMissingNode())
                    .as("tenantId on %s", line.path("message").asString()).isTrue());
            LoggedRequest sent = downstreamCall();
            assertThat(sent.containsHeader(MDCKeys.TENANT_ID)).as("%s: a tenantId header downstream", path).isFalse();
            assertThat(sent.containsHeader(HeaderNames.BAGGAGE) ? sent.getHeader(HeaderNames.BAGGAGE) : "")
                    .as("%s: the downstream baggage", path).doesNotContain(MDCKeys.TENANT_ID);
        }
    }
}
