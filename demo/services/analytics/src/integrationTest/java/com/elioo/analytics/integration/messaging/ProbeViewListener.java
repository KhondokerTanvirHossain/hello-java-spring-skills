package com.elioo.analytics.integration.messaging;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.r2dbc.core.DatabaseClient;

import com.elioo.analytics.core.messaging.ChangeType;
import com.elioo.analytics.core.messaging.CloudEventHeaders;
import com.elioo.analytics.core.messaging.EventEnvelope;
import com.elioo.analytics.core.messaging.EventKey;
import com.elioo.analytics.core.messaging.ViewSql;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

/**
 * A consumer's listener in miniature (GUIDE §16, accepted: P50), for the kit's consuming tests. It
 * keeps {@value #TABLE} a copy of {@value #TOPIC} as a slice's listener in
 * {@code adapter/in/messaging} keeps its {@code <entity>_view}: a plain {@code void} method on the
 * container's thread maps the value with {@link EventEnvelope#read} and applies it with one
 * {@link ViewSql} statement, blocking on the write (the one place {@code block()} is allowed). A
 * {@code DELETED} event marks the row deleted; the tombstone removes a row marked deleted.
 *
 * <p>Each record is logged at DEBUG by its ids (topic, partition, offset, key, event id), never its
 * value, as a slice's listener logs it (spec §5.5); a test that reads the line sets this class's
 * level to DEBUG.
 *
 * <p>Every call is recorded in its {@link Recorder}: the record, the thread, the MDC, and once the
 * write has committed, the version applied. A test may hold an id's write until it releases it.
 *
 * <p>Not a component: a test imports {@link Wiring}, which creates the topic before the listener's
 * container subscribes. The test creates the table ({@link #CREATE_TABLE}) and drops it
 * ({@link #DROP_TABLE}).
 */
public class ProbeViewListener {

    /** The probe's data topic. */
    public static final String TOPIC = "kit.probe.v1";
    /** The probe's view table. */
    public static final String TABLE = "analytics.probe_view";
    /** A view table as a consumer's changeset makes one; the check lets a test make a write fail. */
    public static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
            + "id uuid PRIMARY KEY, "
            + "label text, "
            + "source_version bigint NOT NULL, "
            + "deleted boolean NOT NULL DEFAULT false, "
            + "CHECK (label IS NULL OR label <> 'forbidden'))";
    public static final String DROP_TABLE = "DROP TABLE IF EXISTS " + TABLE;

    private static final Logger log = LoggerFactory.getLogger(ProbeViewListener.class);
    private static final List<String> DATA_COLUMNS = List.of("label");
    private static final String UPSERT = ViewSql.upsert(TABLE, DATA_COLUMNS);
    private static final String MARK_DELETED = ViewSql.markDeleted(TABLE, DATA_COLUMNS);
    private static final String REMOVE_TOMBSTONED = ViewSql.removeTombstoned(TABLE);

    /** The topic's public view: one field. */
    public record Probe(String label) { }

    private final DatabaseClient db;
    private final JsonMapper mapper;
    private final Recorder recorder = new Recorder();

    public ProbeViewListener(DatabaseClient db, JsonMapper mapper) {
        this.db = Objects.requireNonNull(db, "db");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    /** Creates the probe topic, then the listener: the container subscribes to a topic that exists. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Wiring {

        @Bean
        public ProbeViewListener probeViewListener(DatabaseClient databaseClient, JsonMapper jsonMapper) {
            AbstractMessagingIntegrationTest.ensureTopic(TOPIC, true);
            return new ProbeViewListener(databaseClient, jsonMapper);
        }
    }

    public Recorder recorder() {
        return recorder;
    }

    @KafkaListener(topics = TOPIC)
    public void onRecord(ConsumerRecord<String, String> record) {
        recorder.called(record);
        log.debug("Record received: topic={} partition={} offset={} key={} eventId={}", record.topic(),
                record.partition(), record.offset(), record.key(), eventIdOf(record));
        UUID id = EventKey.parse(record.key()).id();
        EventEnvelope<Probe> event = record.value() == null ? null
                : EventEnvelope.read(mapper, record.value(), Probe.class);
        recorder.holdIfAsked(id);
        if (event == null) {
            db.sql(REMOVE_TOMBSTONED).bind("id", id).fetch().rowsUpdated().block();
        } else {
            write(event).block();
        }
        recorder.applied(id, event == null ? null : event.version());
    }

    /** The one statement that applies {@code event}: the version-conditional upsert, or the deleted mark. */
    public Mono<Long> write(EventEnvelope<Probe> event) {
        if (ChangeType.DELETED.value().equals(event.change())) {
            return db.sql(MARK_DELETED)
                    .bind("id", event.id())
                    .bind("source_version", event.version())
                    .fetch().rowsUpdated();
        }
        String label = event.data().label();
        DatabaseClient.GenericExecuteSpec upsert = db.sql(UPSERT)
                .bind("id", event.id())
                .bind("source_version", event.version());
        upsert = label == null ? upsert.bindNull("label", String.class) : upsert.bind("label", label);
        return upsert.fetch().rowsUpdated();
    }

    private static String eventIdOf(ConsumerRecord<String, String> record) {
        Header header = record.headers().lastHeader(CloudEventHeaders.ID);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** What the listener did, as the tests read it. */
    public static final class Recorder {

        private static final long HOLD_LIMIT_SECONDS = 60;

        private final AtomicInteger counter = new AtomicInteger();
        private final List<Call> calls = new CopyOnWriteArrayList<>();
        private final List<Applied> applied = new CopyOnWriteArrayList<>();
        private final Map<UUID, Hold> holds = new ConcurrentHashMap<>();

        /**
         * One call of the listener.
         *
         * @param number            the call's number, from 1, across every key
         * @param key               the record's key
         * @param partition         the record's partition
         * @param offset            the record's offset
         * @param thread            the thread the listener ran on
         * @param nonBlockingThread whether Reactor counts that thread as non-blocking (an event loop)
         * @param mdc               the MDC the listener saw
         */
        public record Call(int number, String key, int partition, long offset, String thread,
                boolean nonBlockingThread, Map<String, String> mdc) { }

        /** A write the listener committed: the event's version, or null for a tombstone. */
        public record Applied(UUID id, Long version) { }

        /** A held write: {@code reached} once the listener waits on it, {@code release} to let it go on. */
        public record Hold(CountDownLatch reached, CountDownLatch release) { }

        void called(ConsumerRecord<String, String> record) {
            Map<String, String> mdc = MDC.getCopyOfContextMap();
            calls.add(new Call(counter.incrementAndGet(), record.key(), record.partition(), record.offset(),
                    Thread.currentThread().getName(), Schedulers.isInNonBlockingThread(),
                    mdc == null ? Map.of() : Map.copyOf(mdc)));
        }

        void applied(UUID id, Long version) {
            applied.add(new Applied(id, version));
        }

        /**
         * Waits while a test holds {@code id}'s write.
         *
         * @throws IllegalStateException the hold was not released within a minute, or the wait was interrupted
         */
        void holdIfAsked(UUID id) {
            Hold hold = holds.remove(id);
            if (hold == null) {
                return;
            }
            hold.reached().countDown();
            boolean released;
            try {
                released = hold.release().await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while the write of " + id + " was held", e);
            }
            if (!released) {
                throw new IllegalStateException("the held write of " + id + " was not released within "
                        + HOLD_LIMIT_SECONDS + " s");
            }
        }

        /** Holds the next write of {@code id}, before its statement runs, until the hold is released. */
        public Hold hold(UUID id) {
            Hold hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
            holds.put(id, hold);
            return hold;
        }

        /** How many times the listener has been called, for every key. */
        public int count() {
            return counter.get();
        }

        /** The calls for {@code id}'s records, in the order the listener got them. */
        public List<Call> callsFor(UUID id) {
            String key = AbstractMessagingIntegrationTest.eventKey(id);
            return calls.stream().filter(call -> key.equals(call.key())).toList();
        }

        /** The versions applied to {@code id}'s row, in the order they committed; null for a tombstone. */
        public List<Long> appliedFor(UUID id) {
            return applied.stream().filter(write -> write.id().equals(id)).map(Applied::version).toList();
        }
    }
}
