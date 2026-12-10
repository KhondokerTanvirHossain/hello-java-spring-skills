package {{root}}.integration.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.reactive.TransactionalOperator;

import {{root}}.core.audit.AuditAction;
import {{root}}.core.audit.AuditJob;
import {{root}}.core.audit.AuditOutbox;
import {{root}}.core.audit.AuditSubject;
import {{root}}.core.filters.MDCKeys;
import {{root}}.core.messaging.CloudEventHeaders;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.security.Caller;
import {{root}}.core.security.CallerContextFilter;
import {{root}}.core.util.Ids;
import {{root}}.integration.TestTenancy;
import {{root}}.integration.messaging.AbstractMessagingIntegrationTest;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.Context;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link AuditOutbox} on the reactive stack against real Postgres (P46, spec §5.1): an audit event is
 * one {@code outbox_event} row written in the caller's transaction, so it commits and rolls back with
 * the change, is refused without a transaction, names the caller or the job as the actor, and carries
 * the request's trace id and client request id, read from the Reactor context. The payload is read
 * back through the application's own {@link JsonMapper}. The servlet stack's test of the same name
 * asks the same questions and expects the same answers.
 */
@DisplayName("AuditOutbox on the reactive stack")
@TestPropertySource(properties = "elioo.audit.enabled=true")
class AuditOutboxIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TYPE = "appointment";

    @Autowired
    private AuditOutbox audit;

    @Autowired
    private TransactionalOperator transaction;

    @Autowired
    private ObservationRegistry observations;

    @Autowired
    private Tracer tracer;

    @Autowired
    private JsonMapper mapper;

    @Autowired
    private MessagingProperties messagingProperties;

    @Value("${spring.application.name}")
    private String app;

    /** An audit view in miniature: the patient is the subject of every record about them. */
    record AppointmentView(UUID id, @AuditSubject UUID patientId, String status, String note) { }

    /** One {@code outbox_event} row as stored. */
    record StoredRow(String topic, String eventKey, JsonNode headers, JsonNode payload) { }

    private List<StoredRow> rows() {
        return testData.sql("SELECT topic, event_key, headers::text AS headers, payload::text AS payload FROM "
                        + messagingProperties.outboxTable() + " ORDER BY seq")
                .map(row -> new StoredRow(row.get("topic", String.class), row.get("event_key", String.class),
                        mapper.readTree(row.get("headers", String.class)),
                        mapper.readTree(row.get("payload", String.class))))
                .all().collectList().block();
    }

    /** The caller as the security filters leave them in the Reactor context. */
    private static Context signedIn(String userId, String... roles) {
        return ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken(userId, "n/a",
                Arrays.stream(roles).map(role -> "ROLE_" + role).toArray(String[]::new)));
    }

    /** The record key of {@code id}'s audit event: {@code [<tenant>:]appointment:<id>}. */
    private static String auditKey(UUID id) {
        return TestTenancy.defaultTenant().map(tenant -> tenant + ":").orElse("") + TYPE + ":" + id;
    }

    private Mono<Void> update(UUID id, AppointmentView before, AppointmentView after) {
        return audit.changed(TYPE, id, before, after, AuditAction.UPDATED);
    }

    @Test
    @DisplayName("one row in the caller's transaction: topic, key, ce_id, ce_type, and only the changed field")
    void writesOneOutboxRowInCallersTransaction() {
        UUID id = Ids.newId();
        UUID patient = Ids.newId();

        update(id, new AppointmentView(id, patient, "BOOKED", "first"),
                new AppointmentView(id, patient, "BOOKED", "second"))
                .as(transaction::transactional)
                .contextWrite(defaultTenant())
                .contextWrite(signedIn("u1", "DOCTOR"))
                .block();

        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(app + ".audit.v1");
            assertThat(row.eventKey()).isEqualTo(auditKey(id));
            assertThat(row.headers().path(CloudEventHeaders.ID).asString())
                    .isEqualTo(row.payload().path("auditId").asString());
            assertThat(row.headers().path(CloudEventHeaders.TYPE).asString()).isEqualTo(app + ".audit");
            assertThat(row.payload().path("action").asString()).isEqualTo("UPDATED");
            assertThat(row.payload().path("subjectId").asString()).isEqualTo(patient.toString());
            assertThat(row.payload().path("changes").propertyNames()).containsExactly("note");
            assertThat(row.payload().path("changes").path("note").path("before").asString()).isEqualTo("first");
            assertThat(row.payload().path("changes").path("note").path("after").asString()).isEqualTo("second");
        });
    }

    @Test
    @DisplayName("a transaction that fails after the audit call leaves no audit row")
    void rollbackRemovesAuditRow() {
        UUID id = Ids.newId();
        Mono<Void> failing = update(id, new AppointmentView(id, null, "BOOKED", "a"),
                new AppointmentView(id, null, "BOOKED", "b"))
                .then(Mono.error(new IllegalStateException("the use case failed after the audit call")));

        assertThatThrownBy(() -> failing.as(transaction::transactional)
                .contextWrite(defaultTenant())
                .contextWrite(signedIn("u1", "DOCTOR")).block())
                .hasMessage("the use case failed after the audit call");

        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("an audit call outside a transaction is refused, and nothing is stored")
    void refusedOutsideTransaction() {
        UUID id = Ids.newId();

        assertThatThrownBy(() -> update(id, new AppointmentView(id, null, "BOOKED", "a"),
                new AppointmentView(id, null, "BOOKED", "b"))
                .contextWrite(signedIn("u1", "DOCTOR")).block())
                .isInstanceOf(IllegalStateException.class);

        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("the actor is the caller: id, USER, and the roles")
    void actorFromCaller() {
        UUID id = Ids.newId();

        update(id, new AppointmentView(id, null, "BOOKED", "a"), new AppointmentView(id, null, "BOOKED", "b"))
                .as(transaction::transactional)
                .contextWrite(defaultTenant())
                .contextWrite(signedIn("u1", "DOCTOR"))
                .block();

        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.payload().path("actor").asString()).isEqualTo("u1");
            assertThat(row.payload().path("actorType").asString()).isEqualTo("USER");
            assertThat(row.payload().path("actorRoles").valueStream().map(JsonNode::asString).toList())
                    .containsExactly("DOCTOR");
        });
    }

    @Test
    @DisplayName("the actor is the request's recorded caller, X-Subject-Ref applied: ref:<value>, the token's roles")
    void actorIsTheRecordedCaller() {
        UUID id = Ids.newId();

        update(id, new AppointmentView(id, null, "BOOKED", "a"), new AppointmentView(id, null, "BOOKED", "b"))
                .as(transaction::transactional)
                .contextWrite(defaultTenant())
                .contextWrite(signedIn("client-a", "DOCTOR"))
                .contextWrite(Context.of(CallerContextFilter.CALLER_ATTRIBUTE,
                        new Caller("ref:doc-17", java.util.Set.of("DOCTOR"), "alpha")))
                .block();

        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.payload().path("actor").asString()).isEqualTo("ref:doc-17");
            assertThat(row.payload().path("actorType").asString()).isEqualTo("USER");
            assertThat(row.payload().path("actorRoles").valueStream().map(JsonNode::asString).toList())
                    .containsExactly("DOCTOR");
        });
    }

    @Test
    @DisplayName("with no caller the actor is the named job, else the service itself, as SYSTEM")
    void systemActorWithJobName() {
        UUID id = Ids.newId();
        AppointmentView before = new AppointmentView(id, null, "BOOKED", "a");
        AppointmentView after = new AppointmentView(id, null, "BOOKED", "b");

        update(id, before, after).as(transaction::transactional)
                .contextWrite(defaultTenant())
                .contextWrite(AuditJob.named("nightly-close")).block();
        update(id, before, after).as(transaction::transactional).contextWrite(defaultTenant()).block();

        List<StoredRow> rows = rows();
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).payload().path("actor").asString()).isEqualTo("system:nightly-close");
        assertThat(rows.get(0).payload().path("actorType").asString()).isEqualTo("SYSTEM");
        assertThat(rows.get(1).payload().path("actor").asString()).isEqualTo("system:" + app);
        assertThat(rows.get(1).payload().path("actorType").asString()).isEqualTo("SYSTEM");
    }

    @Test
    @DisplayName("the request's trace id and client-request-id are on the event")
    void traceIdAndClientRequestIdRecorded() {
        UUID id = Ids.newId();
        Observation request = Observation.start("audit-outbox-test", observations);
        TraceContext requestSpan;
        try (Observation.Scope scope = request.openScope()) {
            requestSpan = tracer.currentSpan().context();
        }

        try {
            update(id, new AppointmentView(id, null, "BOOKED", "a"), new AppointmentView(id, null, "BOOKED", "b"))
                    .as(transaction::transactional)
                .contextWrite(defaultTenant())
                    .contextWrite(signedIn("u1", "DOCTOR"))
                    .contextWrite(Context.of(ObservationThreadLocalAccessor.KEY, request,
                            MDCKeys.CLIENT_REQUEST_ID, "abc-1"))
                    .block();
        } finally {
            request.stop();
        }

        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.payload().path("traceId").asString()).isEqualTo(requestSpan.traceId());
            assertThat(row.payload().path("clientRequestId").asString()).isEqualTo("abc-1");
        });
    }

    @Test
    @DisplayName("a write after publishOn(boundedElastic) still carries the trace id")
    void recordsTraceIdOnReactiveChain() {
        UUID id = Ids.newId();
        Observation request = Observation.start("audit-outbox-test", observations);
        TraceContext requestSpan;
        try (Observation.Scope scope = request.openScope()) {
            requestSpan = tracer.currentSpan().context();
        }

        try {
            Mono.<Void>empty()
                    .publishOn(Schedulers.boundedElastic())
                    .then(update(id, new AppointmentView(id, null, "BOOKED", "a"),
                            new AppointmentView(id, null, "BOOKED", "b")))
                    .as(transaction::transactional)
                .contextWrite(defaultTenant())
                    .contextWrite(signedIn("u1", "DOCTOR"))
                    .contextWrite(Context.of(ObservationThreadLocalAccessor.KEY, request))
                    .block();
        } finally {
            request.stop();
        }

        assertThat(rows()).singleElement().satisfies(row ->
                assertThat(row.payload().path("traceId").asString()).isEqualTo(requestSpan.traceId()));
    }

    @Test
    @DisplayName("a page of 4 views of 3 subjects records 3 events")
    void pageRecordsOneRowPerSubject() {
        UUID first = Ids.newId();
        UUID second = Ids.newId();
        UUID third = Ids.newId();
        List<AppointmentView> page = List.of(
                new AppointmentView(Ids.newId(), first, "BOOKED", "a"),
                new AppointmentView(Ids.newId(), first, "BOOKED", "b"),
                new AppointmentView(Ids.newId(), second, "BOOKED", "c"),
                new AppointmentView(Ids.newId(), third, "BOOKED", "d"));

        audit.viewedPage(TYPE, page, "LIST_APPOINTMENTS")
                .as(transaction::transactional)
                .contextWrite(defaultTenant())
                .contextWrite(signedIn("u1", "DOCTOR"))
                .block();

        List<StoredRow> rows = rows();
        assertThat(rows).hasSize(3);
        assertThat(rows).extracting(row -> row.payload().path("subjectId").asString())
                .containsExactlyInAnyOrder(first.toString(), second.toString(), third.toString());
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.payload().path("action").asString()).isEqualTo("VIEWED");
            assertThat(row.payload().path("purpose").asString()).isEqualTo("LIST_APPOINTMENTS");
        });
    }

    @Test
    @DisplayName("with tenancy the row carries the tenant: key, tenant-id header, payload and tenant_id column (P51)")
    @EnabledIf(value = "{{root}}.integration.TestTenancy#servesTenants",
            disabledReason = "A service without tenancy has no tenant to carry")
    void auditRowCarriesTenantUnderTenancy() {
        UUID id = Ids.newId();
        String tenant = TestTenancy.defaultTenant().orElseThrow();

        update(id, new AppointmentView(id, null, "BOOKED", "a"), new AppointmentView(id, null, "BOOKED", "b"))
                .as(transaction::transactional)
                .contextWrite(defaultTenant())
                .contextWrite(signedIn("u1", "DOCTOR"))
                .block();

        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.eventKey()).isEqualTo(tenant + ":" + TYPE + ":" + id);
            assertThat(row.headers().path(CloudEventHeaders.TENANT_ID).asString()).isEqualTo(tenant);
            assertThat(row.payload().path("tenantId").asString()).isEqualTo(tenant);
        });
        // identity-only (rls) keeps the outbox in the service schema, without a tenant_id column
        if (TestTenancy.placesTenants()) {
            assertThat(testData.sql("SELECT tenant_id FROM " + messagingProperties.outboxTable())
                    .map(row -> row.get("tenant_id", String.class)).all().collectList().block())
                    .containsExactly(tenant);
        }
    }
}
