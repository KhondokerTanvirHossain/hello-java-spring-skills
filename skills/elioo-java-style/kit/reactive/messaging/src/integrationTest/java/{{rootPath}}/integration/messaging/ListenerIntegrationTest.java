package {{root}}.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.EventEnvelope;
import {{root}}.core.messaging.MessagingProperties;
import {{root}}.core.messaging.OutboxMetrics;
import {{root}}.core.messaging.OutboxRelay;
import {{root}}.core.messaging.OutboxSender;
import {{root}}.core.messaging.OutboxStore;
import {{root}}.core.messaging.OutboxWriter;
import {{root}}.core.messaging.RelayLock;
import {{root}}.core.messaging.RoundResult;
import {{root}}.core.messaging.TraceContextCodec;
import {{root}}.core.util.Ids;
import {{root}}.integration.messaging.ProbeViewListener.Probe;
import {{root}}.integration.messaging.ProbeViewListener.Recorder;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consuming on the reactive stack against real Postgres and Kafka (P50, spec §5.4), through
 * {@link ProbeViewListener} and the container settings of {@code messaging.properties}: an event
 * is applied only when its version is newer than the row's, so a duplicate, a late older event or
 * a resend after a crash changes nothing; {@code DELETED} leaves a marker that only the tombstone
 * removes; a partition's records are applied one at a time, in order, on a container thread; and
 * the offset is committed only once the write has. The servlet stack's test of the same name asks
 * the same questions and expects the same answers.
 */
@DisplayName("Listener on the reactive stack")
@Import(ProbeViewListener.Wiring.class)
class ListenerIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = ProbeViewListener.TOPIC;
    /** Not the service's own lock id, nor another relay test's. */
    private static final long LOCK_ID = 5_005_080L;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final long SEND_SECONDS = 10;
    /** How long a read of the whole topic polls: its records are there already. */
    private static final Duration READ = Duration.ofSeconds(5);
    private static final JsonMapper JSON = new JsonMapper();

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
    private MessagingProperties messagingProperties;

    @Value("${spring.application.name}")
    private String groupId;

    private Recorder recorder;
    private final List<OutboxRelay> relays = new ArrayList<>();

    /** A row of the view, as the tests compare it. */
    record ViewRow(String label, long sourceVersion, boolean deleted) { }

    @BeforeEach
    void createView() {
        databaseClient.sql(ProbeViewListener.CREATE_TABLE).then().block();
        recorder = listener.recorder();
    }

    /** Every test waits for its own records, so no write is in flight when the table goes. */
    @AfterEach
    void stopRelaysAndDropView() throws InterruptedException {
        for (OutboxRelay relay : relays) {
            CountDownLatch stopped = new CountDownLatch(1);
            relay.stop(stopped::countDown);
            assertThat(stopped.await(10, TimeUnit.SECONDS)).as("relay stopped").isTrue();
            relay.destroy();
        }
        databaseClient.sql(ProbeViewListener.DROP_TABLE).then().block();
    }

    /** An event's value as the relay sends it; {@code label} null on {@code DELETED}. */
    private static String event(UUID id, long version, ChangeType change, String label) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id.toString());
        value.put("version", version);
        value.put("change", change.value());
        value.put("occurredAt", Instant.now().toString());
        value.put("data", change.isDeleted() ? null : Map.of("label", label));
        return JSON.writeValueAsString(value);
    }

    /** {@code id}'s record as its owner's relay sends it: keyed by {@link #eventKey}, with the tenant's header. */
    private static ProducerRecord<String, String> record(UUID id, String value) {
        return withDefaultTenant(new ProducerRecord<>(TOPIC, eventKey(id), value));
    }

    private SendResult<String, String> send(UUID id, long version, ChangeType change, String label) {
        return kafkaTemplate.send(record(id, event(id, version, change, label)))
                .orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
    }

    private void sendTombstone(UUID id) {
        kafkaTemplate.send(record(id, null)).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
    }

    /** Waits until the listener has committed {@code writes} writes of {@code id}. */
    private void awaitApplied(UUID id, int writes) {
        await().atMost(WAIT).until(() -> recorder.appliedFor(id).size() >= writes);
    }

    private Optional<ViewRow> row(UUID id) {
        return databaseClient.sql("SELECT label, source_version, deleted FROM " + ProbeViewListener.TABLE
                        + " WHERE id = :id")
                .bind("id", id)
                .map(row -> new ViewRow(row.get("label", String.class), row.get("source_version", Long.class),
                        row.get("deleted", Boolean.class)))
                .one().blockOptional();
    }

    /** The transaction that last wrote the row: unchanged when an apply wrote nothing. */
    private String xmin(UUID id) {
        return databaseClient.sql("SELECT xmin::text AS xmin FROM " + ProbeViewListener.TABLE + " WHERE id = :id")
                .bind("id", id)
                .map(row -> row.get("xmin", String.class))
                .one().block();
    }

    /** The group's committed offset on {@code partition}, or -1 when it has committed none there. */
    private long committedOffset(int partition) throws Exception {
        try (AdminClient admin = AdminClient.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers()))) {
            OffsetAndMetadata committed = admin.listConsumerGroupOffsets(groupId).partitionsToOffsetAndMetadata()
                    .get(SEND_SECONDS, TimeUnit.SECONDS).get(new TopicPartition(TOPIC, partition));
            return committed == null ? -1 : committed.offset();
        }
    }

    @Test
    @DisplayName("an event newer than the row is applied")
    void newerVersionIsApplied() {
        UUID id = Ids.newId();
        send(id, 1, ChangeType.CREATED, "one");
        send(id, 2, ChangeType.UPDATED, "two");

        awaitApplied(id, 2);
        assertThat(row(id)).contains(new ViewRow("two", 2, false));
    }

    @Test
    @DisplayName("an event older than the row changes nothing")
    void olderVersionIsIgnored() {
        UUID id = Ids.newId();
        send(id, 3, ChangeType.UPDATED, "three");
        send(id, 2, ChangeType.UPDATED, "two");

        awaitApplied(id, 2);
        assertThat(row(id)).contains(new ViewRow("three", 3, false));
    }

    @Test
    @DisplayName("an event received twice is applied once: the second write changes no row")
    void duplicateIsIgnored() {
        UUID id = Ids.newId();
        send(id, 1, ChangeType.CREATED, "one");
        awaitApplied(id, 1);
        String firstWrite = xmin(id);

        send(id, 1, ChangeType.CREATED, "one");

        awaitApplied(id, 2);
        assertThat(row(id)).contains(new ViewRow("one", 1, false));
        assertThat(xmin(id)).as("the row's last writer").isEqualTo(firstWrite);
    }

    @Test
    @DisplayName("two events of one key written at once leave the higher version, every time")
    void twoEventsOfOneKeyAtOnceEndAtTheHigher() {
        // Two threads, so the two writes really overlap: each starts on its own once both are ready.
        Scheduler writers = Schedulers.newParallel("probe-writer", 2);
        try {
            for (int repetition = 0; repetition < 20; repetition++) {
                UUID id = Ids.newId();
                // Half the runs race on an existing row, half on the insert itself.
                if (repetition % 2 == 0) {
                    listener.write(envelope(id, 1, "one")).block();
                }
                CyclicBarrier start = new CyclicBarrier(2);
                Mono<Long> two = writeAfter(start, envelope(id, 2, "two"), writers);
                Mono<Long> three = writeAfter(start, envelope(id, 3, "three"), writers);

                // The lower version is issued first in half the runs and last in the other half.
                boolean higherFirst = repetition / 2 % 2 == 1;
                (higherFirst ? Mono.zip(three, two) : Mono.zip(two, three)).block(Duration.ofSeconds(SEND_SECONDS));

                assertThat(row(id)).as("repetition %d", repetition).contains(new ViewRow("three", 3, false));
            }
        } finally {
            writers.dispose();
        }
    }

    /** Writes {@code event} on a thread of {@code writers}, once the other writer is ready too. */
    private Mono<Long> writeAfter(CyclicBarrier start, EventEnvelope<Probe> event, Scheduler writers) {
        return Mono.fromCallable(() -> start.await(SEND_SECONDS, TimeUnit.SECONDS))
                .subscribeOn(writers)
                .then(Mono.defer(() -> listener.write(event)));
    }

    private static EventEnvelope<Probe> envelope(UUID id, long version, String label) {
        return new EventEnvelope<>(id, version, ChangeType.UPDATED.value(), Instant.now(), new Probe(label));
    }

    @Test
    @DisplayName("after DELETED, an older UPDATED does not bring the row back")
    void deletedThenOlderUpdatedStaysDeleted() {
        UUID id = Ids.newId();
        send(id, 1, ChangeType.CREATED, "one");
        send(id, 2, ChangeType.DELETED, null);
        send(id, 1, ChangeType.UPDATED, "one");

        awaitApplied(id, 3);
        assertThat(row(id)).contains(new ViewRow(null, 2, true));
    }

    @Test
    @DisplayName("DELETED for an id never seen leaves a deleted marker: an older UPDATED stays out, the tombstone removes it")
    void deletedForUnknownIdLeavesAMarker() {
        UUID id = Ids.newId();
        send(id, 4, ChangeType.DELETED, null);
        awaitApplied(id, 1);
        assertThat(row(id)).contains(new ViewRow(null, 4, true));

        send(id, 3, ChangeType.UPDATED, "three");
        awaitApplied(id, 2);
        assertThat(row(id)).contains(new ViewRow(null, 4, true));

        sendTombstone(id);
        awaitApplied(id, 3);
        assertThat(row(id)).isEmpty();
    }

    @Test
    @DisplayName("a tombstone never removes a live row")
    void tombstoneNeverRemovesALiveRow() {
        UUID id = Ids.newId();
        send(id, 1, ChangeType.CREATED, "one");
        sendTombstone(id);

        awaitApplied(id, 2);
        assertThat(row(id)).contains(new ViewRow("one", 1, false));
    }

    @Test
    @DisplayName("a partition's records are applied one at a time, in offset order")
    void recordsOfAPartitionAreAppliedInOrder() {
        UUID id = Ids.newId();
        List<SendResult<String, String>> sent = new ArrayList<>();
        LongStream.rangeClosed(1, 50).mapToObj(version -> kafkaTemplate.send(record(id,
                        event(id, version, version == 1 ? ChangeType.CREATED : ChangeType.UPDATED, "v" + version))))
                .toList()
                .forEach(send -> sent.add(send.orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join()));

        awaitApplied(id, 50);
        assertThat(recorder.appliedFor(id)).containsExactlyElementsOf(LongStream.rangeClosed(1, 50).boxed().toList());
        assertThat(recorder.callsFor(id)).extracting(Recorder.Call::offset)
                .containsExactlyElementsOf(sent.stream().map(result -> result.getRecordMetadata().offset()).toList());
        assertThat(row(id)).contains(new ViewRow("v50", 50, false));
    }

    @Test
    @DisplayName("the offset is committed only after the write: while the write is held, the group's offset stays before the record")
    void offsetCommittedOnlyAfterTheWrite() throws Exception {
        UUID id = Ids.newId();
        Recorder.Hold hold = recorder.hold(id);
        SendResult<String, String> sent = send(id, 1, ChangeType.CREATED, "one");
        int partition = sent.getRecordMetadata().partition();
        long offset = sent.getRecordMetadata().offset();

        assertThat(hold.reached().await(WAIT.toSeconds(), TimeUnit.SECONDS)).as("listener reached the write").isTrue();
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10))
                .until(() -> committedOffset(partition) <= offset);
        assertThat(row(id)).isEmpty();

        hold.release().countDown();

        awaitApplied(id, 1);
        assertThat(row(id)).contains(new ViewRow("one", 1, false));
        await().atMost(WAIT).until(() -> committedOffset(partition) > offset);
    }

    /** The outbox store of a process that dies after its sends, before marking them: the first marking fails. */
    private static final class MarkingFailsOnce extends OutboxStore {

        private final AtomicBoolean failed = new AtomicBoolean();

        MarkingFailsOnce(DatabaseClient db, TransactionalOperator tx, String outboxTable, Clock clock) {
            super(db, tx, outboxTable, clock);
        }

        @Override
        public Mono<Long> markPublished(List<Long> seqs) {
            if (failed.compareAndSet(false, true)) {
                return Mono.error(new IllegalStateException("the process ended before marking (test)"));
            }
            return super.markPublished(seqs);
        }
    }

    /** A relay as the kit wires it, on a lock session of its own, never started: the test runs its rounds. */
    private OutboxRelay relay(OutboxStore store) {
        RelayLock lock = new RelayLock(unpooled(connectionFactory), LOCK_ID,
                "{{service}}-outbox-relay-lock-listener");
        MessagingProperties properties = new MessagingProperties(true, outbox(), new MessagingProperties.Relay(
                true, Duration.ofMillis(200), 500, LOCK_ID, Duration.ofDays(7), Duration.ofHours(1)), null);
        OutboxRelay relay = new OutboxRelay(store, lock, new OutboxSender(kafkaTemplate, traceContextCodec),
                new OutboxMetrics(new SimpleMeterRegistry(), Clock.systemUTC()), properties, Clock.systemUTC());
        relays.add(relay);
        return relay;
    }

    /** The outbox table: the service's own, or with tenancy {@code platform.outbox_event} (R9). */
    private String outbox() {
        return messagingProperties.outboxTable();
    }

    @Test
    @DisplayName("an event sent again after the relay failed to mark it leaves the view as the first send did")
    void resentAfterCrashLeavesTheViewUnchanged() {
        UUID id = Ids.newId();
        writer.write(TOPIC, id, ChangeType.CREATED, 1, new Probe("one")).as(transaction::transactional)
                .contextWrite(defaultTenant()).block();
        OutboxRelay relay = relay(new MarkingFailsOnce(databaseClient, transaction, outbox(), Clock.systemUTC()));

        assertThatThrownBy(() -> relay.round().block()).hasMessageContaining("before marking");
        awaitApplied(id, 1);
        ViewRow first = row(id).orElseThrow();
        String firstWrite = xmin(id);

        assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 1, 1, false));

        awaitApplied(id, 2);
        List<ConsumerRecord<String, String>> records = consumeAll(TOPIC, READ).stream()
                .filter(record -> record.key().equals(eventKey(id))).toList();
        assertThat(records).as("the topic holds the event twice").hasSize(2);
        assertThat(records.get(1).value()).isEqualTo(records.get(0).value());
        assertThat(row(id)).contains(first);
        assertThat(first).isEqualTo(new ViewRow("one", 1, false));
        assertThat(xmin(id)).as("the row's last writer").isEqualTo(firstWrite);
    }

    @Test
    @DisplayName("the listener runs on a container thread, never a Reactor thread")
    void listenerRunsOnAContainerThreadNotAReactorThread() {
        UUID id = Ids.newId();
        send(id, 1, ChangeType.CREATED, "one");

        awaitApplied(id, 1);
        assertThat(recorder.callsFor(id)).singleElement().satisfies(call -> {
            assertThat(call.nonBlockingThread()).as("Schedulers.isInNonBlockingThread()").isFalse();
            assertThat(call.thread()).doesNotStartWith("reactor-").doesNotStartWith("parallel-");
        });
    }
}
