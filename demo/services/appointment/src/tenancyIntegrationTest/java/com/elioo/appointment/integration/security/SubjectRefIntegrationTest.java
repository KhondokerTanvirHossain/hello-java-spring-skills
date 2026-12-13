package com.elioo.appointment.integration.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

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
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerContextFilter;
import com.elioo.appointment.core.security.SubjectRef;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.LogLines;
import com.elioo.appointment.integration.TestTraceparents;

import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/**
 * {@code X-Subject-Ref} (P51, R16), with tenancy on: only an {@code api-client} token may act for a
 * subject it names; the header becomes {@code userId = ref:<value>}, in the {@code Caller} and on
 * every log line. Any other token's header is ignored with one WARN that never holds the value. The
 * servlet stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("X-Subject-Ref")
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "elioo.tenancy.enabled=true")
@Import({WhoAmIRoute.class, SubjectRefIntegrationTest.Routes.class})
class SubjectRefIntegrationTest extends AbstractIntegrationTest {

    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final String LOGGING_PATH = "/api/v1/test/kit-a/subject-ref-log";
    private static final String CONTEXT_PATH = "/api/v1/test/kit-a/subject-ref-context";
    private static final String AUDITOR_PATH = "/api/v1/test/kit-a/subject-ref-auditor";
    private static final Logger log = LoggerFactory.getLogger(SubjectRefIntegrationTest.class);

    /** A handler that logs one line, so the lines after authentication can be read; one that answers the auditor. */
    @TestConfiguration
    static class Routes {

        @Bean
        RouterFunction<ServerResponse> subjectRefLogRoute(ReactiveAuditorAware<String> auditor) {
            return route().GET(LOGGING_PATH, request -> {
                log.info("subject-ref handler");
                return ServerResponse.ok().bodyValue("ok");
            }).GET(CONTEXT_PATH, request -> Mono.deferContextual(context -> ServerResponse.ok()
                    .bodyValue(context.<Caller>get(CallerContextFilter.CALLER_ATTRIBUTE).userId())))
                    .GET(AUDITOR_PATH, request -> auditor.getCurrentAuditor()
                            .flatMap(name -> ServerResponse.ok().bodyValue(name))).build();
        }
    }

    @Test
    @DisplayName("an api-client token acts as the opaque doctor: ref:<value>, the client's roles, its tenant")
    void apiClientTokenActsAsTheOpaqueDoctor() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("client-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.SUBJECT_REF, "doc-17");
                })
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.userId").isEqualTo("ref:doc-17")
                .jsonPath("$.roles[0]").isEqualTo("KIT-A")
                .jsonPath("$.roles.length()").isEqualTo(1)
                .jsonPath("$.tenantId").isEqualTo("alpha");
    }

    @Test
    @DisplayName("the subject ref is the auditor of the request's writes, as in the audit trail")
    void subjectRefIsTheAuditor() {
        webTestClient.get().uri(AUDITOR_PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("client-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.SUBJECT_REF, "doc-17");
                })
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class).isEqualTo("ref:doc-17");
    }

    @Test
    @DisplayName("the subject ref is the userId on every log line after authentication")
    void subjectRefIsTheLogUserId(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();

        webTestClient.get().uri(LOGGING_PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("client-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                    headers.set(HeaderNames.SUBJECT_REF, "doc-" + RUN);
                })
                .exchange()
                .expectStatus().isOk();

        // the response line is written after the client has its answer: wait for the handler line, which is written before it
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(LogLines.withMessage(output, "subject-ref handler")).as("the handler line").hasSize(1));
        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        List<JsonNode> authenticated = lines.stream().filter(line -> !line.path(MDCKeys.USER_ID).isMissingNode()).toList();
        assertThat(authenticated).as("lines after authentication, the handler's among them")
                .anyMatch(line -> "subject-ref handler".equals(line.path("message").asString()));
        assertThat(authenticated).allSatisfy(line -> assertThat(line.path(MDCKeys.USER_ID).asString())
                .as("userId on %s", line.path("message").asString()).isEqualTo("ref:doc-" + RUN));
        assertThat(output.getOut()).as("the client's own subject is never the userId of this request")
                .doesNotContain("\"userId\":\"client-a\"");
    }

    @Test
    @DisplayName("any other token's X-Subject-Ref is ignored, with exactly one WARN that never holds the value")
    void userTokenIgnoresSubjectRefWithOneWarn(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        String value = "leak-" + RUN;

        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forTenant("user-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                    headers.set(HeaderNames.SUBJECT_REF, value);
                })
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.userId").isEqualTo("user-a")
                .jsonPath("$.tenantId").isEqualTo("alpha");

        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines.stream().filter(line -> SubjectRef.WARNING.equals(line.path("message").asString())))
                .as("the one warning, with the caller's userId and tenantId").singleElement().satisfies(line -> {
                    assertThat(line.path(MDCKeys.USER_ID).asString()).isEqualTo("user-a");
                    assertThat(line.path(MDCKeys.TENANT_ID).asString()).isEqualTo("alpha");
                });
        assertThat(lines).allSatisfy(line -> assertThat(line.path(MDCKeys.USER_ID).asString("user-a")).isEqualTo("user-a"));
        assertThat(output.getOut().lines().filter(line -> line.contains(value))).as("lines holding the value").isEmpty();
    }

    @Test
    @DisplayName("a malformed X-Subject-Ref with an api-client token is 400 FIELD_INVALID, logged with the client's userId and tenantId, and the value is on no line")
    void malformedSubjectRefIs400(CapturedOutput output) {
        String value = "bad value " + RUN;
        String traceId = TestTraceparents.newTraceId();

        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("client-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                    headers.set(HeaderNames.SUBJECT_REF, value);
                })
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.error.detail").isEqualTo("Invalid header: X-Subject-Ref");

        assertThat(output.getOut().lines().filter(line -> line.contains(value))).as("lines holding the value").isEmpty();
        assertThat(LogLines.withTraceId(output, traceId).stream()
                .filter(line -> line.path("message").asString().startsWith("Request refused at")))
                .as("the refusal's line").isNotEmpty().allSatisfy(line -> {
                    assertThat(line.path(MDCKeys.USER_ID).asString()).isEqualTo("client-a");
                    assertThat(line.path(MDCKeys.TENANT_ID).asString()).isEqualTo("alpha");
                });
    }

    @Test
    @DisplayName("an empty X-Subject-Ref with an api-client token is 400 FIELD_INVALID, not the client itself")
    void emptySubjectRefIs400() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("client-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.SUBJECT_REF, "");
                })
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.error.detail").isEqualTo("Invalid header: X-Subject-Ref");
    }

    @Test
    @DisplayName("a comma-only X-Subject-Ref with an api-client token is 400 FIELD_INVALID, not the client itself")
    void commaOnlySubjectRefIs400() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("client-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.SUBJECT_REF, ",");
                })
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.error.detail").isEqualTo("Invalid header: X-Subject-Ref");
    }

    @Test
    @DisplayName("the request's recorded caller, X-Subject-Ref applied, is in the Reactor context for code that cannot see the exchange")
    void recordedCallerIsInTheReactorContext() {
        webTestClient.get().uri(CONTEXT_PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("client-a", "alpha", "KIT-A"));
                    headers.set(HeaderNames.SUBJECT_REF, "doc-17");
                })
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class).isEqualTo("ref:doc-17");
    }

    @Test
    @DisplayName("an api-client token with no X-Subject-Ref is the client itself")
    void apiClientWithoutHeaderIsTheClient() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.forApiClient("client-a", "alpha", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.userId").isEqualTo("client-a")
                .jsonPath("$.tenantId").isEqualTo("alpha");
    }
}
