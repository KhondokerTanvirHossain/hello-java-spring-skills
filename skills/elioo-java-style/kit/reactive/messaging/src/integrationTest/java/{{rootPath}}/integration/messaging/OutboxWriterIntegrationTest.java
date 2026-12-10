package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.reactive.TransactionalOperator;

import {{root}}.core.filters.MDCKeys;
import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.CloudEventHeaders;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxWriter;
import {{root}}.core.util.Ids;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.contextpropagation.reactor.ReactorBaggage;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link OutboxWriter} on the reactive stack against real Postgres (P50, spec §5.3): the event
 * commits and rolls back with the caller's transaction, is refused without one, a {@code DELETED}
 * is the event then its tombstone, and the row stores the request's {@code traceparent} and
 * {@code userId} baggage (spec §5.5). The servlet stack's test of the same name asks the same
 * questions and expects the same answers.
 */
@DisplayName("OutboxWriter on the reactive stack")
class OutboxWriterIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = "{{service}}.probe.v1";
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionalOperator transaction;

    @Autowired
    private ObservationRegistry observations;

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
                .map(row -> new StoredRow(row.get("seq", Long.class), row.get("id", UUID.class),
                        row.get("topic", String.class), row.get("event_key", String.class),
                        row.get("headers", String.class), row.get("payload", String.class),
                        row.get("created_at", OffsetDateTime.class), row.get("published_at", OffsetDateTime.class)))
                .all().collectList().block();
    }

    private Mono<Void> write(UUID key, ChangeType change, Object data) {
        return writer.write(TOPIC, key, change, 1, data);
    }

    @Test
    @DisplayName("the event is in the outbox once the caller's transaction commits, every column set but published_at")
    void writesInTheCallersTransaction() {
        UUID key = Ids.newId();

        write(key, ChangeType.CREATED, new ProbeChanged("a")).as(transaction::transactional)
                .contextWrite(defaultTenant()).block();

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
        Mono<Void> failing = write(Ids.newId(), ChangeType.CREATED, new ProbeChanged("a"))
                .then(Mono.error(new IllegalStateException("the use case failed after the write")));

        assertThatThrownBy(() -> failing.as(transaction::transactional).contextWrite(defaultTenant()).block())
                .hasMessage("the use case failed after the write");

        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("a write outside a transaction is refused, and nothing is stored")
    void refusesOutsideATransaction() {
        assertThatThrownBy(() -> write(Ids.newId(), ChangeType.CREATED, new ProbeChanged("a")).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("OutboxWriter needs the caller's transaction");

        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("DELETED writes the event, then the tombstone after it, with no payload")
    void deletedWritesTwoRowsInOrder() {
        UUID key = Ids.newId();

        write(key, ChangeType.DELETED, null).as(transaction::transactional)
                .contextWrite(defaultTenant()).block();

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
        // The request's context as the reactive stack carries it: the server observation and the
        // caller's userId baggage (CallerContextFilter) in the Reactor context, not in thread-locals.
        Observation request = Observation.start("outbox-writer-test", observations);
        TraceContext requestSpan;
        try (Observation.Scope scope = request.openScope()) {
            requestSpan = tracer.currentSpan().context();
        }

        try {
            write(Ids.newId(), ChangeType.CREATED, new ProbeChanged("a"))
                    .as(transaction::transactional)
                    .contextWrite(defaultTenant())
                    .contextWrite(ReactorBaggage.append(Map.of(MDCKeys.USER_ID, "u-42")))
                    .contextWrite(Context.of(ObservationThreadLocalAccessor.KEY, request))
                    .block();
        } finally {
            request.stop();
        }

        assertThat(rows()).singleElement().satisfies(row -> {
            JsonNode headers = row.headersJson();
            // The request's own span is the parent; the flags are the sampler's (sampled, and a random trace id).
            assertThat(headers.path(CloudEventHeaders.TRACEPARENT).asString())
                    .startsWith("00-" + requestSpan.traceId() + "-" + requestSpan.spanId() + "-");
            assertThat(headers.path(CloudEventHeaders.BAGGAGE).asString()).contains("userId=u-42");
        });
    }
}
