package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import {{root}}.core.filters.MDCKeys;
import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.CloudEventHeaders;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxWriter;
import {{root}}.core.security.TenantContext;
import {{root}}.core.util.Ids;

import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link OutboxWriter} on the servlet stack against real Postgres (P50, spec §5.3): the event
 * commits and rolls back with the caller's transaction, is refused without one, a {@code DELETED}
 * is the event then its tombstone, and the row stores the request's {@code traceparent} and
 * {@code userId} baggage (spec §5.5). The reactive stack's test of the same name asks the same
 * questions and expects the same answers.
 */
@DisplayName("OutboxWriter on the servlet stack")
class OutboxWriterIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = "{{service}}.probe.v1";
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private Tracer tracer;

    @Autowired
    private MessagingProperties messagingProperties;

    /** A topic's public view in miniature. */
    record ProbeChanged(String label) { }

    /** One {@code outbox_event} row as stored. */
    record StoredRow(Long seq, UUID id, String topic, String eventKey, String headers, String payload,
                     OffsetDateTime createdAt, OffsetDateTime publishedAt) {

        JsonNode headersJson() {
            return JSON.readTree(headers);
        }
    }

    private List<StoredRow> rows() {
        return testData.sql("SELECT seq, id, topic, event_key, headers::text AS headers, payload::text AS payload,"
                        + " created_at, published_at FROM " + messagingProperties.outboxTable() + " ORDER BY seq")
                .query((rs, rowNum) -> new StoredRow(rs.getObject("seq", Long.class), rs.getObject("id", UUID.class),
                        rs.getString("topic"), rs.getString("event_key"), rs.getString("headers"), rs.getString("payload"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getObject("published_at", OffsetDateTime.class)))
                .list();
    }

    private void write(UUID key, ChangeType change, Object data) {
        writer.write(TOPIC, key, change, 1, data);
    }

    /** {@code work} in a transaction, as the default caller's use case runs it: with tenancy, that tenant's (P51). */
    private void inTransaction(Runnable work) {
        try (TenantContext.Scope tenant = bindDefaultTenant()) {
            transaction.executeWithoutResult(status -> work.run());
        }
    }

    @Test
    @DisplayName("the event is in the outbox once the caller's transaction commits, every column set but published_at")
    void writesInTheCallersTransaction() {
        UUID key = Ids.newId();

        inTransaction(() -> write(key, ChangeType.CREATED, new ProbeChanged("a")));

        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.seq()).isNotNull();
            assertThat(row.id()).isNotNull();
            assertThat(row.topic()).isEqualTo(TOPIC);
            assertThat(row.eventKey()).isEqualTo(eventKey(key));
            assertThat(row.headersJson().path(CloudEventHeaders.ID).asString()).isEqualTo(row.id().toString());
            assertThat(JSON.readTree(row.payload()).path("data").path("label").asString()).isEqualTo("a");
            assertThat(row.createdAt()).isNotNull();
            assertThat(row.publishedAt()).isNull();
        });
    }

    @Test
    @DisplayName("a transaction that fails after the write leaves no event")
    void rollbackRemovesTheEvent() {
        assertThatThrownBy(() -> inTransaction(() -> {
            write(Ids.newId(), ChangeType.CREATED, new ProbeChanged("a"));
            throw new IllegalStateException("the use case failed after the write");
        })).hasMessage("the use case failed after the write");

        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("a write outside a transaction is refused, and nothing is stored")
    void refusesOutsideATransaction() {
        assertThatThrownBy(() -> write(Ids.newId(), ChangeType.CREATED, new ProbeChanged("a")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("OutboxWriter needs the caller's transaction");

        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("DELETED writes the event, then the tombstone after it, with no payload")
    void deletedWritesTwoRowsInOrder() {
        UUID key = Ids.newId();

        inTransaction(() -> write(key, ChangeType.DELETED, null));

        List<StoredRow> rows = rows();
        assertThat(rows).hasSize(2);
        StoredRow deleted = rows.get(0);
        StoredRow tombstone = rows.get(1);
        assertThat(JSON.readTree(deleted.payload()).path("change").asString()).isEqualTo("DELETED");
        assertThat(tombstone.seq()).isGreaterThan(deleted.seq());
        assertThat(tombstone.eventKey()).isEqualTo(eventKey(key));
        assertThat(tombstone.payload()).isNull();
    }

    @Test
    @DisplayName("the stored headers carry the request's traceparent and userId baggage")
    void headersCarryTheRequestsTraceAndUserId() {
        // The request's context as the servlet stack carries it: the server span and the caller's
        // userId baggage (CallerContextFilter) in scope on the request's thread.
        Span request = tracer.nextSpan().name("outbox-writer-test").start();
        try (Tracer.SpanInScope span = tracer.withSpan(request);
             BaggageInScope baggage = tracer.createBaggageInScope(MDCKeys.USER_ID, "u-42")) {
            inTransaction(() -> write(Ids.newId(), ChangeType.CREATED, new ProbeChanged("a")));
        } finally {
            request.end();
        }

        assertThat(rows()).singleElement().satisfies(row -> {
            JsonNode headers = row.headersJson();
            // The request's own span is the parent; the flags are the sampler's (sampled, and a random trace id).
            assertThat(headers.path(CloudEventHeaders.TRACEPARENT).asString())
                    .startsWith("00-" + request.context().traceId() + "-" + request.context().spanId() + "-");
            assertThat(headers.path(CloudEventHeaders.BAGGAGE).asString()).contains("userId=u-42");
        });
    }
}
