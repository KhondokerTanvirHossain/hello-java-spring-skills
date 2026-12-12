package com.elioo.analytics.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.analytics.core.filters.MDCKeys;
import com.elioo.analytics.core.messaging.ChangeType;
import com.elioo.analytics.core.messaging.CloudEventHeaders;
import com.elioo.analytics.core.messaging.MessagingProperties;
import com.elioo.analytics.core.messaging.OutboxMetrics;
import com.elioo.analytics.core.messaging.OutboxRelay;
import com.elioo.analytics.core.messaging.OutboxSender;
import com.elioo.analytics.core.messaging.OutboxStore;
import com.elioo.analytics.core.messaging.OutboxWriter;
import com.elioo.analytics.core.messaging.RelayLock;
import com.elioo.analytics.core.messaging.RoundResult;
import com.elioo.analytics.core.messaging.TraceContextCodec;
import com.elioo.analytics.core.util.Ids;
import com.elioo.analytics.integration.LogLines;
import com.elioo.analytics.integration.messaging.ProbeViewListener.Probe;
import com.elioo.analytics.integration.messaging.ProbeViewListener.Recorder;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.contextpropagation.reactor.ReactorBaggage;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import reactor.util.context.Context;
import tools.jackson.databind.JsonNode;

/**
 * From the request to the consumer's log lines on the reactive stack, against real Postgres and
 * Kafka (P50, spec §5.5): the event written inside a request's span and {@code userId} baggage is
 * sent by the relay as a child of that span, and the listener of {@link ProbeViewListener} runs with
 * the request's {@code traceId} and {@code userId} in its MDC; a row stored without a context starts
 * a new trace; the listener's log line names the record by its ids and never its payload.
 *
 * <p>Tracing is as the service runs it: on (Boot's default), sampling 1.0 from
 * {@code application.properties}, export off ({@code AbstractIntegrationTest}). No property is set
 * here, so the class shares the listener tests' context and its one consumer of the probe topic.
 * The servlet stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Tracing from request to consumer on the reactive stack")
@Import(ProbeViewListener.Wiring.class)
@ExtendWith(OutputCaptureExtension.class)
@DisabledIf(value = "com.elioo.analytics.integration.TestTenancy#servesTenants",
        disabledReason = "With tenancy the outbox is platform.outbox_event, written in a tenant transaction only (R9);"
                + " TenantMessagingIntegrationTest.consumerRunsInTheRequestsTraceAndUser covers the tenant path")
class MessagingTracingIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = ProbeViewListener.TOPIC;
    private static final String OUTBOX = SCHEMA + ".outbox_event";
    /** Not the service's own lock id, nor another relay test's. */
    private static final long LOCK_ID = 5_005_090L;
    private static final Duration WAIT = Duration.ofSeconds(30);
    /** How long a read of the whole topic polls: its records are there already. */
    private static final Duration READ = Duration.ofSeconds(5);
    private static final String USER = "u-42";

    @Autowired
    private ProbeViewListener listener;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionalOperator transaction;

    @Autowired
    private TraceContextCodec traceContextCodec;

    @Autowired
    private ConnectionFactory connectionFactory;

    @Autowired
    private ObservationRegistry observations;

    @Autowired
    private Tracer tracer;

    @Autowired
    private LoggingSystem loggingSystem;

    private Recorder recorder;
    private final List<OutboxRelay> relays = new ArrayList<>();

    /** The probe logs each record at DEBUG, as a slice's listener does; this class reads those lines. */
    @BeforeEach
    void createViewAndLogTheProbe() {
        databaseClient.sql(ProbeViewListener.CREATE_TABLE).then().block();
        recorder = listener.recorder();
        loggingSystem.setLogLevel(ProbeViewListener.class.getName(), LogLevel.DEBUG);
    }

    /** Every test waits for its own records, so no write is in flight when the table goes. */
    @AfterEach
    void stopRelaysAndDropView() throws InterruptedException {
        loggingSystem.setLogLevel(ProbeViewListener.class.getName(), null);
        for (OutboxRelay relay : relays) {
            CountDownLatch stopped = new CountDownLatch(1);
            relay.stop(stopped::countDown);
            assertThat(stopped.await(10, TimeUnit.SECONDS)).as("relay stopped").isTrue();
            relay.destroy();
        }
        databaseClient.sql(ProbeViewListener.DROP_TABLE).then().block();
    }

    /** A relay as the kit wires it, on a lock session of its own, never started: the test runs its rounds. */
    private OutboxRelay relay() {
        RelayLock lock = new RelayLock(((ConnectionPool) connectionFactory).unwrap(), LOCK_ID,
                "analytics-outbox-relay-lock-tracing");
        MessagingProperties properties = new MessagingProperties(true, OUTBOX, new MessagingProperties.Relay(
                true, Duration.ofMillis(200), 500, LOCK_ID, Duration.ofDays(7), Duration.ofHours(1)), null);
        OutboxRelay relay = new OutboxRelay(new OutboxStore(databaseClient, transaction, OUTBOX, Clock.systemUTC()),
                lock, new OutboxSender(kafkaTemplate, traceContextCodec),
                new OutboxMetrics(new SimpleMeterRegistry(), Clock.systemUTC()), properties, Clock.systemUTC());
        relays.add(relay);
        return relay;
    }

    /**
     * Writes {@code id}'s CREATED event in a transaction, as a request's use case does: the server
     * observation and the caller's {@code userId} baggage in the Reactor context, not in thread-locals.
     *
     * @return the request span's context
     */
    private TraceContext writeInRequest(UUID id, String label) {
        Observation request = Observation.start("messaging-tracing-test", observations);
        TraceContext requestSpan;
        try (Observation.Scope scope = request.openScope()) {
            requestSpan = tracer.currentSpan().context();
        }
        try {
            writer.write(TOPIC, id, ChangeType.CREATED, 1, new Probe(label))
                    .as(transaction::transactional)
                    .contextWrite(ReactorBaggage.append(Map.of(MDCKeys.USER_ID, USER)))
                    .contextWrite(Context.of(ObservationThreadLocalAccessor.KEY, request))
                    .block();
        } finally {
            request.stop();
        }
        return requestSpan;
    }

    /** Writes {@code id}'s CREATED event in a transaction, with no span or baggage in scope. */
    private void writeOutsideAnyRequest(UUID id) {
        assertThat(tracer.currentSpan()).as("a span in scope").isNull();
        writer.write(TOPIC, id, ChangeType.CREATED, 1, new Probe("one")).as(transaction::transactional).block();
    }

    /** Sends every unpublished row in one round, then waits until the listener has applied {@code id}'s. */
    private Recorder.Call sendAndConsume(UUID id) {
        assertThat(relay().round().block()).isEqualTo(new RoundResult(true, 1, 1, false));
        await().atMost(WAIT).until(() -> recorder.appliedFor(id).size() >= 1);
        return recorder.callsFor(id).getFirst();
    }

    private ConsumerRecord<String, String> sentRecord(UUID id) {
        List<ConsumerRecord<String, String>> records = consumeAll(TOPIC, READ).stream()
                .filter(record -> id.toString().equals(record.key())).toList();
        assertThat(records).as("records of %s", id).hasSize(1);
        return records.getFirst();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private String storedHeaders(UUID id) {
        return databaseClient.sql("SELECT headers::text AS headers FROM " + OUTBOX + " WHERE event_key = :key")
                .bind("key", id.toString())
                .map(row -> row.get("headers", String.class))
                .one().block();
    }

    @Test
    @DisplayName("the consumer runs in the request's trace with its userId, under a producer span of its own")
    void consumerLogLineCarriesTheRequestsTraceAndUser() {
        UUID id = Ids.newId();
        TraceContext request = writeInRequest(id, "one");

        Recorder.Call call = sendAndConsume(id);

        assertThat(call.mdc()).containsEntry(MDCKeys.TRACE_ID, request.traceId())
                .containsEntry(MDCKeys.USER_ID, USER);
        String traceparent = header(sentRecord(id), CloudEventHeaders.TRACEPARENT);
        assertThat(traceparent).matches("00-" + request.traceId() + "-[0-9a-f]{16}-[0-9a-f]{2}");
        assertThat(traceparent.split("-")[2]).as("the producer span's id").isNotEqualTo(request.spanId());
    }

    @Test
    @DisplayName("a row stored without a trace context is sent in a new trace with no userId, whatever the sending thread holds")
    void rowWithoutStoredContextStartsANewTrace() {
        UUID id = Ids.newId();
        writeOutsideAnyRequest(id);
        assertThat(storedHeaders(id)).doesNotContain(CloudEventHeaders.TRACEPARENT)
                .doesNotContain(CloudEventHeaders.BAGGAGE);

        // Another span and userId in scope where the round runs: neither is the row's.
        Span sender = tracer.nextSpan().name("sender-context").start();
        Recorder.Call call;
        try (Tracer.SpanInScope span = tracer.withSpan(sender);
             BaggageInScope baggage = tracer.createBaggageInScope(MDCKeys.USER_ID, "u-sender")) {
            call = sendAndConsume(id);
        } finally {
            sender.end();
        }

        assertThat(call.mdc().get(MDCKeys.TRACE_ID)).as("the consumer's traceId").isNotBlank()
                .isNotEqualTo(sender.context().traceId());
        assertThat(call.mdc()).doesNotContainKey(MDCKeys.USER_ID);
        assertThat(header(sentRecord(id), CloudEventHeaders.TRACEPARENT))
                .matches("00-" + call.mdc().get(MDCKeys.TRACE_ID) + "-[0-9a-f]{16}-[0-9a-f]{2}");
    }

    @Test
    @DisplayName("the consumer's log line names topic, partition, offset, key and event id, with the request's trace and user, never the payload")
    void consumerLogLinesNameIdsNeverThePayload(CapturedOutput output) {
        UUID id = Ids.newId();
        String label = "label-" + Ids.newId();
        TraceContext request = writeInRequest(id, label);

        Recorder.Call call = sendAndConsume(id);

        String eventId = header(sentRecord(id), CloudEventHeaders.ID);
        assertThat(eventId).as("the record's ce_id").isNotBlank();
        List<JsonNode> lines = LogLines.json(output).stream()
                .filter(line -> line.path("message").asString().contains("key=" + id)).toList();
        assertThat(lines).as("log lines of %s", id).isNotEmpty().allSatisfy(line -> {
            assertThat(line.path("message").asString()).contains(
                    "topic=" + TOPIC,
                    "partition=" + call.partition(),
                    "offset=" + call.offset(),
                    "key=" + id,
                    "eventId=" + eventId);
            assertThat(line.path(MDCKeys.TRACE_ID).asString()).isEqualTo(request.traceId());
            assertThat(line.path(MDCKeys.USER_ID).asString()).isEqualTo(USER);
        });
        assertThat(output.getOut()).doesNotContain(label);
    }
}
