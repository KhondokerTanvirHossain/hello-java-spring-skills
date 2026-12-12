package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.testcontainers.kafka.KafkaContainer;

import com.elioo.appointment.core.config.DatabaseAliases;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.messaging.ChangeType;
import com.elioo.appointment.core.messaging.CloudEventHeaders;
import com.elioo.appointment.core.messaging.EventEnvelope;
import com.elioo.appointment.core.messaging.EventKey;
import com.elioo.appointment.core.messaging.MessagingProperties;
import com.elioo.appointment.core.messaging.MissingTenantException;
import com.elioo.appointment.core.messaging.OutboxMetrics;
import com.elioo.appointment.core.messaging.OutboxRelay;
import com.elioo.appointment.core.messaging.OutboxRelays;
import com.elioo.appointment.core.messaging.OutboxSender;
import com.elioo.appointment.core.messaging.OutboxStore;
import com.elioo.appointment.core.messaging.OutboxWriter;
import com.elioo.appointment.core.messaging.RelayLock;
import com.elioo.appointment.core.messaging.RepublishRunner;
import com.elioo.appointment.core.messaging.RepublishTenants;
import com.elioo.appointment.core.messaging.Republisher;
import com.elioo.appointment.core.messaging.RoundResult;
import com.elioo.appointment.core.messaging.TopicName;
import com.elioo.appointment.core.messaging.TraceContextCodec;
import com.elioo.appointment.core.messaging.ViewSql;
import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.tenancy.RemovedTenantException;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantKeyMismatchException;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.contextpropagation.reactor.ReactorBaggage;
import io.r2dbc.spi.ConnectionFactories;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka carries the tenant (P51, T§5.7): an event written in a tenant's transaction keeps that tenant in its outbox row,
 * its {@code tenant-id} header and its key ({@code <slug>:<id>}); a consumer writes in the tenant its record's header
 * names, a record without one goes to the dead-letter topic at once, and one naming a tenant the directory does not hold
 * yet waits in place until it does; the relay runs once per database, and a republish once per tenant. The consumer is
 * {@link TenantProbeListener}, a slice's listener in miniature that writes {@code probe_view} in each tenant's schema
 * through the tenant transaction; it blocks on its write, so the tenant bound on the listener's thread is carried into
 * the Reactor context. Under tenancy, too, the consumer runs in the writing request's trace with its {@code userId}, and
 * each database's relay rides out a Kafka outage on its own (the base kit's {@code MessagingTracingIntegrationTest} and
 * {@code KafkaOutageIntegrationTest} ask the same of the single outbox). The servlet stack's test of the same name asks the
 * same questions and expects the same answers.
 */
@DisplayName("Kafka carries the tenant")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
@Import(TenantMessagingIntegrationTest.Wiring.class)
class TenantMessagingIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = TenantProbeListener.TOPIC;
    private static final String OUTBOX = "platform.outbox_event";
    /** Every test tenant, with epsilon, which the directory does not hold until a test adds it. */
    private static final List<String> SHARED_TENANTS = List.of("alpha", "beta", "north-clinic", "gamma", "omega",
            "epsilon");
    private static final String OWN_TENANT = "delta";
    /** Not the service's own lock id, nor another relay test's. */
    private static final long LOCK_ID = 5_005_190L;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final long SEND_SECONDS = 10;
    private static final JsonMapper JSON = new JsonMapper();
    private static final String USER = "u-42";
    /** The same image as every other Kafka here (P50 Versions): a broker of the outage test's own, paused through Docker. */
    private static final String KAFKA_IMAGE = "apache/kafka:4.2.2";
    /** A producer that knows no metadata: {@code max.block.ms} (5 s) and a second for the round's own work. */
    private static final Duration COLD_ROUND_LIMIT = Duration.ofSeconds(6);
    private static final Duration RECOVERY = Duration.ofSeconds(120);

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionalOperator transaction;

    @Autowired
    private TraceContextCodec traceContextCodec;

    @Autowired
    private TenantDirectory directory;

    @Autowired
    private TenantProbeListener listener;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private ObjectProvider<RepublishTenants> republishTenants;

    @Autowired
    private ObservationRegistry observations;

    @Autowired
    private Tracer tracer;

    @Autowired
    private ProducerFactory<String, String> producerFactory;

    @Autowired
    private DatabaseAliases databaseAliases;

    @Value("${spring.application.name}")
    private String service;

    /** The probe's view table in every test tenant's schema, as the migrator makes a tenant's tables. */
    @BeforeAll
    static void createViews() throws SQLException {
        TenancySql.provision(null, "epsilon");
        forEachTenant(TenancySql.SHARED_ALIAS, SHARED_TENANTS, TenantMessagingIntegrationTest::createView);
        forEachTenant(TenancySql.OWN_ALIAS, List.of(OWN_TENANT), TenantMessagingIntegrationTest::createView);
    }

    @AfterAll
    static void dropViews() throws SQLException {
        forEachTenant(TenancySql.SHARED_ALIAS, SHARED_TENANTS, (statement, schema) ->
                statement.execute("DROP TABLE IF EXISTS " + schema + ".probe_view"));
        forEachTenant(TenancySql.OWN_ALIAS, List.of(OWN_TENANT), (statement, schema) ->
                statement.execute("DROP TABLE IF EXISTS " + schema + ".probe_view"));
    }

    /** One statement per tenant schema of a database. */
    private interface SchemaStatement {
        void run(Statement statement, String schema) throws SQLException;
    }

    private static void forEachTenant(String alias, List<String> slugs, SchemaStatement work) throws SQLException {
        try (Connection superuser = TenancySql.superuser(TenancySql.databaseOf(alias));
                Statement statement = superuser.createStatement()) {
            for (String slug : slugs) {
                work.run(statement, TenantNames.schema(slug));
            }
        }
    }

    private static void createView(Statement statement, String schema) throws SQLException {
        statement.execute("DROP TABLE IF EXISTS " + schema + ".probe_view");
        statement.execute("SET ROLE tenant_owner");
        statement.execute("CREATE TABLE " + schema + ".probe_view (id uuid PRIMARY KEY, label text,"
                + " source_version bigint NOT NULL, deleted boolean NOT NULL DEFAULT false)");
        statement.execute("RESET ROLE");
    }

    /** What the base's cleanup cannot reach: epsilon's view, and {@code own-1}'s view and outbox. */
    @BeforeEach
    @AfterEach
    void emptyTheRest() throws SQLException {
        forEachTenant(TenancySql.SHARED_ALIAS, List.of("epsilon"), (statement, schema) ->
                statement.execute("TRUNCATE " + schema + ".probe_view"));
        forEachTenant(TenancySql.OWN_ALIAS, List.of(OWN_TENANT), (statement, schema) ->
                statement.execute("TRUNCATE " + schema + ".probe_view, " + OUTBOX));
    }

    // --- records and rows ------------------------------------------------------------------------

    /** An event's value as an owner's relay sends it; {@code label} null on {@code DELETED}. */
    private static String event(UUID id, long version, ChangeType change, String label) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id.toString());
        value.put("version", version);
        value.put("change", change.value());
        value.put("occurredAt", Instant.now().toString());
        value.put("data", change.isDeleted() ? null : Map.of("label", label));
        return JSON.writeValueAsString(value);
    }

    /** Sends {@code value} under {@code key}, with a {@code tenant-id} header when {@code tenant} is not null. */
    private void send(String tenant, String key, String value) {
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, key, value);
        record.headers().add(CloudEventHeaders.ID, Ids.newId().toString().getBytes(StandardCharsets.UTF_8));
        if (tenant != null) {
            record.headers().add(CloudEventHeaders.TENANT_ID, tenant.getBytes(StandardCharsets.UTF_8));
        }
        kafkaTemplate.send(record).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
    }

    /** Sends {@code tenant}'s change of {@code id}, keyed {@code <tenant>:<id>}. */
    private void sendChange(String tenant, UUID id, long version, ChangeType change, String label) {
        send(tenant, new EventKey(tenant, id).value(), event(id, version, change, label));
    }

    /** The labels of {@code probe_view} rows of {@code id} in a tenant's schema, as the superuser; deleted ones as {@code -}. */
    private static List<String> view(String tenant, UUID id) throws SQLException {
        String alias = OWN_TENANT.equals(tenant) ? TenancySql.OWN_ALIAS : TenancySql.SHARED_ALIAS;
        List<String> labels = new ArrayList<>();
        try (Connection superuser = TenancySql.superuser(TenancySql.databaseOf(alias));
                Statement statement = superuser.createStatement();
                ResultSet rows = statement.executeQuery("SELECT CASE WHEN deleted THEN '-' ELSE label END FROM "
                        + TenantNames.schema(tenant) + ".probe_view WHERE id = '" + id + "'")) {
            while (rows.next()) {
                labels.add(rows.getString(1));
            }
        }
        return labels;
    }

    /** One column of a database's {@code platform.outbox_event}, in seq order, as the superuser. */
    private static List<String> outbox(String alias, String column) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection superuser = TenancySql.superuser(TenancySql.databaseOf(alias));
                Statement statement = superuser.createStatement();
                ResultSet rows = statement.executeQuery("SELECT " + column + " FROM " + OUTBOX + " ORDER BY seq")) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** {@code tenant}'s change, written as a use case writes it: in the tenant's transaction. */
    private void writeChange(String tenant, UUID id, String label) {
        writer.write(TOPIC, id, ChangeType.CREATED, 1, new TenantProbeListener.Probe(label))
                .as(transaction::transactional)
                .contextWrite(TenantContext.with(tenant))
                .block();
    }

    private double retries(String kind) {
        return meterRegistry.get("elioo.messaging.retries").tag("kind", kind).counter().count();
    }

    // --- the tests --------------------------------------------------------------------------------

    @Test
    @DisplayName("an alpha change: its outbox row is alpha's, and the record the relay sends has tenant-id alpha and key alpha:<id>")
    void outboxRowCarriesTenant() throws SQLException {
        UUID id = Ids.newId();

        writeChange("alpha", id, "one");

        assertThat(outbox(TenancySql.SHARED_ALIAS, "tenant_id")).containsExactly("alpha");
        assertThat(outbox(TenancySql.SHARED_ALIAS, "event_key")).containsExactly("alpha:" + id);
        assertThat(outbox(TenancySql.SHARED_ALIAS, "headers->>'" + CloudEventHeaders.TENANT_ID + "'"))
                .containsExactly("alpha");

        OutboxRelay relay = relay();
        try {
            assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 1, 1, false));
        } finally {
            relay.stop();
        }
        ConsumerRecord<String, String> sent = consumeAll(TOPIC, Integer.MAX_VALUE, Duration.ofSeconds(5)).stream()
                .filter(record -> ("alpha:" + id).equals(record.key())).findFirst().orElseThrow();
        assertThat(header(sent, CloudEventHeaders.TENANT_ID)).isEqualTo("alpha");
        await().atMost(WAIT).untilAsserted(() -> assertThat(view("alpha", id)).containsExactly("one"));
    }

    /** A relay over the platform database as the kit wires one, on a lock session of its own, never started. */
    private OutboxRelay relay() {
        MessagingProperties properties = new MessagingProperties(true, OUTBOX, new MessagingProperties.Relay(
                true, Duration.ofMillis(200), 500, LOCK_ID, Duration.ofDays(7), Duration.ofHours(1)), null);
        RelayLock lock = new RelayLock(ConnectionFactories.get(TenancySql.r2dbcUrl(TenancySql.databaseOf(
                TenancySql.SHARED_ALIAS)).replace("r2dbc:postgresql://", "r2dbc:postgresql://" + TenancySql.APP_LOGIN
                + ":" + TenancySql.APP_PASSWORD + "@")), LOCK_ID, "appointment-outbox-relay-lock-tenant-test");
        return new OutboxRelay(new OutboxStore(databaseClient, transaction, OUTBOX, Clock.systemUTC()), lock,
                new OutboxSender(kafkaTemplate, traceContextCodec),
                new OutboxMetrics(new SimpleMeterRegistry(), Clock.systemUTC()), properties, Clock.systemUTC());
    }

    @Test
    @DisplayName("a record with tenant-id beta is written in beta's schema, never alpha's")
    void consumerWritesIntoHeaderTenant() throws SQLException {
        UUID id = Ids.newId();

        sendChange("beta", id, 1, ChangeType.CREATED, "beta's");

        await().atMost(WAIT).untilAsserted(() -> assertThat(view("beta", id)).containsExactly("beta's"));
        assertThat(view("alpha", id)).isEmpty();
    }

    @Test
    @DisplayName("a record without a tenant goes to the dead-letter topic at once, with no retry, its error class MissingTenantException")
    void kafkaMessageWithoutTenantGoesToDlt() {
        String deadLetters = TopicName.deadLetter(service, TOPIC);
        UUID id = Ids.newId();
        double poisonRetries = retries("poison");

        send(null, id.toString(), event(id, 1, ChangeType.CREATED, "no tenant"));

        List<ConsumerRecord<String, String>> letters = new ArrayList<>();
        await().atMost(WAIT).until(() -> {
            letters.clear();
            consumeAll(deadLetters, Integer.MAX_VALUE, Duration.ofSeconds(1)).stream()
                    .filter(letter -> id.toString().equals(letter.key())).forEach(letters::add);
            return !letters.isEmpty();
        });
        assertThat(letters).singleElement().satisfies(letter -> {
            assertThat(header(letter, KafkaHeaders.DLT_EXCEPTION_FQCN)).isEqualTo(MissingTenantException.class.getName());
            assertThat(letter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_MESSAGE)).isNull();
        });
        assertThat(retries("poison")).as("no retry").isEqualTo(poisonRetries);
        assertThat(listener.keys()).as("the listener never ran").doesNotContain(id.toString());
    }

    @Test
    @DisplayName("a tombstone keyed beta:<id> removes beta's deleted row, and alpha's row of the same id stays")
    void tombstoneWithTenantKeyDeletesInThatTenant() throws SQLException {
        UUID id = Ids.newId();
        sendChange("alpha", id, 2, ChangeType.DELETED, null);
        sendChange("beta", id, 2, ChangeType.DELETED, null);
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(view("alpha", id)).containsExactly("-");
            assertThat(view("beta", id)).containsExactly("-");
        });

        send("beta", new EventKey("beta", id).value(), null);

        await().atMost(WAIT).untilAsserted(() -> assertThat(view("beta", id)).isEmpty());
        assertThat(view("alpha", id)).containsExactly("-");
    }

    @Test
    @DisplayName("a republish runs once per tenant, in it: alpha's and beta's entities give two outbox rows, each its own tenant's")
    void republishRunsPerTenant() throws Exception {
        UUID alphaId = Ids.newId();
        UUID betaId = Ids.newId();
        forEachTenant(TenancySql.SHARED_ALIAS, List.of("alpha"), (statement, schema) -> statement.execute(
                "INSERT INTO " + schema + ".probe_view (id, label, source_version) VALUES ('" + alphaId + "', 'a', 3)"));
        forEachTenant(TenancySql.SHARED_ALIAS, List.of("beta"), (statement, schema) -> statement.execute(
                "INSERT INTO " + schema + ".probe_view (id, label, source_version) VALUES ('" + betaId + "', 'b', 5)"));
        CompletableFuture<Integer> exited = new CompletableFuture<>();
        GenericApplicationContext republishRun = new GenericApplicationContext();
        republishRun.registerBean(Republisher.class, () -> new ViewRepublisher(databaseClient, transaction, writer));
        MessagingProperties properties = new MessagingProperties(true, OUTBOX, new MessagingProperties.Relay(
                true, Duration.ofMillis(200), 500, null, Duration.ofDays(7), Duration.ofHours(1)), TOPIC);
        RepublishRunner runner = new RepublishRunner(properties,
                republishRun.getBeanFactory().getBeanProvider(Republisher.class),
                republishTenants, republishRun, exited::complete);
        republishRun.getBeanFactory().registerSingleton("republishRunner", runner);
        republishRun.refresh();

        runner.run(new DefaultApplicationArguments());
        republishRun.publishEvent(new ApplicationReadyEvent(new SpringApplication(), new String[0], republishRun,
                Duration.ZERO));

        assertThat(exited.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isZero();
        assertThat(outbox(TenancySql.SHARED_ALIAS, "tenant_id || ' ' || event_key"))
                .containsExactlyInAnyOrder("alpha alpha:" + alphaId, "beta beta:" + betaId);
        assertThat(outbox(TenancySql.OWN_ALIAS, "event_key")).isEmpty();
    }

    /** The probe's republisher: every live row of the subscriber's tenant's {@code probe_view}, in one page. */
    private record ViewRepublisher(DatabaseClient db, TransactionalOperator transaction, OutboxWriter writer)
            implements Republisher {

        /** A live row as the republisher reads it. */
        private record Live(UUID id, String label, long version) { }

        @Override
        public String topic() {
            return TOPIC;
        }

        @Override
        public Mono<Long> republishAll() {
            return db.sql("SELECT id, label, source_version FROM probe_view WHERE NOT deleted ORDER BY id FOR SHARE")
                    .map(row -> new Live(row.get("id", UUID.class), row.get("label", String.class),
                            row.get("source_version", Long.class)))
                    .all()
                    .collectList()
                    .flatMap(page -> Flux.fromIterable(page)
                            .concatMap(live -> writer.write(TOPIC, live.id(), ChangeType.UPDATED, live.version(),
                                    new TenantProbeListener.Probe(live.label())))
                            .then(Mono.just((long) page.size())))
                    .as(transaction::transactional);
        }
    }

    @Test
    @DisplayName("a record for a tenant the directory does not hold yet waits in place (TENANT_NOT_READY is transient), then applies once it does")
    void unknownTenantHeaderRetriesUntilTheDirectoryHasIt() throws SQLException {
        UUID id = Ids.newId();
        double transientRetries = retries("transient");

        sendChange("epsilon", id, 1, ChangeType.CREATED, "epsilon's");

        await().atMost(WAIT).until(() -> retries("transient") > transientRetries);
        assertThat(view("epsilon", id)).isEmpty();

        directory.apply("epsilon", """
                {"id": "epsilon", "name": "Epsilon", "status": "active", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"%s": {"database": "shared-1", "schema": "t_epsilon"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(TenancySql.CONTEXT));

        await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> assertThat(view("epsilon", id))
                .containsExactly("epsilon's"));
    }

    @Test
    @DisplayName("a record for a tenant the directory holds as removed goes to the dead-letter topic at once, never retried in place")
    void removedTenantRecordGoesToDlt() {
        directory.apply("theta", """
                {"id": "theta", "name": "Theta", "status": "removed", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """);
        String deadLetters = TopicName.deadLetter(service, TOPIC);
        UUID id = Ids.newId();
        String key = new EventKey("theta", id).value();
        double transientRetries = retries("transient");
        double poisonRetries = retries("poison");

        sendChange("theta", id, 1, ChangeType.CREATED, "theta's");

        List<ConsumerRecord<String, String>> letters = new ArrayList<>();
        await().atMost(WAIT).until(() -> {
            letters.clear();
            consumeAll(deadLetters, Integer.MAX_VALUE, Duration.ofSeconds(1)).stream()
                    .filter(letter -> key.equals(letter.key())).forEach(letters::add);
            return !letters.isEmpty();
        });
        assertThat(letters).singleElement().satisfies(letter -> assertThat(header(letter, KafkaHeaders.DLT_EXCEPTION_FQCN))
                .isEqualTo(RemovedTenantException.class.getName()));
        assertThat(retries("transient")).as("never retried in place").isEqualTo(transientRetries);
        assertThat(retries("poison")).as("no retry").isEqualTo(poisonRetries);
        assertThat(listener.keys()).as("the listener never ran").doesNotContain(key);
    }

    @Test
    @DisplayName("a record whose key names beta under a tenant-id header of alpha goes to the dead-letter topic at once; neither tenant gets it")
    void headerAndKeyTenantMismatchGoesToDlt() throws SQLException {
        String deadLetters = TopicName.deadLetter(service, TOPIC);
        UUID id = Ids.newId();
        String key = new EventKey("beta", id).value();
        double poisonRetries = retries("poison");

        send("alpha", key, event(id, 1, ChangeType.CREATED, "mismatched"));

        List<ConsumerRecord<String, String>> letters = new ArrayList<>();
        await().atMost(WAIT).until(() -> {
            letters.clear();
            consumeAll(deadLetters, Integer.MAX_VALUE, Duration.ofSeconds(1)).stream()
                    .filter(letter -> key.equals(letter.key())).forEach(letters::add);
            return !letters.isEmpty();
        });
        assertThat(letters).singleElement().satisfies(letter -> assertThat(header(letter, KafkaHeaders.DLT_EXCEPTION_FQCN))
                .isEqualTo(TenantKeyMismatchException.class.getName()));
        assertThat(retries("poison")).as("no retry").isEqualTo(poisonRetries);
        assertThat(listener.keys()).as("the listener never ran").doesNotContain(key);
        assertThat(view("alpha", id)).isEmpty();
        assertThat(view("beta", id)).isEmpty();
    }

    @Test
    @DisplayName("an alpha change written in a request: the consumer runs in that request's trace with its userId, in alpha")
    void consumerRunsInTheRequestsTraceAndUser() throws SQLException {
        UUID id = Ids.newId();
        Observation request = Observation.start("tenant-messaging-tracing-test", observations);
        TraceContext requestSpan;
        try (Observation.Scope scope = request.openScope()) {
            requestSpan = tracer.currentSpan().context();
        }
        try {
            writer.write(TOPIC, id, ChangeType.CREATED, 1, new TenantProbeListener.Probe("traced"))
                    .as(transaction::transactional)
                    .contextWrite(TenantContext.with("alpha"))
                    .contextWrite(ReactorBaggage.append(Map.of(MDCKeys.USER_ID, USER)))
                    .contextWrite(Context.of(ObservationThreadLocalAccessor.KEY, request))
                    .block();
        } finally {
            request.stop();
        }
        String key = new EventKey("alpha", id).value();

        OutboxRelay relay = relay();
        try {
            assertThat(relay.round().block()).isEqualTo(new RoundResult(true, 1, 1, false));
        } finally {
            relay.stop();
        }

        await().atMost(WAIT).until(() -> listener.mdc().containsKey(key));
        assertThat(listener.mdc().get(key)).containsEntry(MDCKeys.TRACE_ID, requestSpan.traceId())
                .containsEntry(MDCKeys.USER_ID, USER);
        assertThat(listener.tenants()).containsEntry(key, "alpha");
        ConsumerRecord<String, String> sent = consumeAll(TOPIC, Integer.MAX_VALUE, Duration.ofSeconds(5)).stream()
                .filter(record -> key.equals(record.key())).findFirst().orElseThrow();
        assertThat(header(sent, CloudEventHeaders.TRACEPARENT))
                .matches("00-" + requestSpan.traceId() + "-[0-9a-f]{16}-[0-9a-f]{2}");
        assertThat(header(sent, CloudEventHeaders.TENANT_ID)).isEqualTo("alpha");
        await().atMost(WAIT).untilAsserted(() -> assertThat(view("alpha", id)).containsExactly("traced"));
    }

    @Test
    @DisplayName("Kafka down: alpha's change (shared-1) and delta's (own-1) commit, each database's relay ends its rounds marking nothing; Kafka back: both are sent")
    void eachDatabasesRelayRidesOutAKafkaOutage() throws InterruptedException, SQLException {
        KafkaContainer outage = new KafkaContainer(KAFKA_IMAGE).withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
        outage.start();
        DefaultKafkaProducerFactory<String, String> producer = null;
        OutboxRelays relays = null;
        try {
            ensureTopic(outage.getBootstrapServers(), TOPIC, true);
            producer = (DefaultKafkaProducerFactory<String, String>)
                    ((DefaultKafkaProducerFactory<String, String>) producerFactory).copyWithConfigurationOverride(
                            Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, outage.getBootstrapServers()));
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            MessagingProperties properties = new MessagingProperties(true, OUTBOX, new MessagingProperties.Relay(
                    true, Duration.ofMillis(200), 500, LOCK_ID, Duration.ofDays(7), Duration.ofHours(1)), null);
            relays = OutboxRelays.perDatabase(databaseAliases, databaseClient, transaction, properties,
                    new OutboxSender(new KafkaTemplate<>(producer), traceContextCodec), meters, Clock.systemUTC(), service);
            assertThat(relays.relays()).containsOnlyKeys(TenancySql.SHARED_ALIAS, TenancySql.OWN_ALIAS);
            UUID alphaId = Ids.newId();
            UUID deltaId = Ids.newId();

            outage.getDockerClient().pauseContainerCmd(outage.getContainerId()).exec();
            try {
                writeChange("alpha", alphaId, "alpha's");
                writeChange(OWN_TENANT, deltaId, "delta's");
                assertThat(unpublished(TenancySql.SHARED_ALIAS)).as("alpha's write commits, Kafka down").isEqualTo(1);
                assertThat(unpublished(TenancySql.OWN_ALIAS)).as("delta's write commits, Kafka down").isEqualTo(1);

                for (Map.Entry<String, OutboxRelay> relay : relays.relays().entrySet()) {
                    long start = System.nanoTime();
                    assertThat(relay.getValue().round().block()).as(relay.getKey())
                            .isEqualTo(new RoundResult(true, 1, 0, true));
                    assertThat(Duration.ofNanos(System.nanoTime() - start)).as("%s's round", relay.getKey())
                            .isLessThan(COLD_ROUND_LIMIT);
                    assertThat(meters.get("elioo.outbox.send.failures").tag("database", relay.getKey()).counter().count())
                            .as("%s's failures", relay.getKey()).isEqualTo(1.0);
                }
                assertThat(unpublished(TenancySql.SHARED_ALIAS) + unpublished(TenancySql.OWN_ALIAS)).as("nothing marked")
                        .isEqualTo(2);
            } finally {
                outage.getDockerClient().unpauseContainerCmd(outage.getContainerId()).exec();
            }

            long deadline = System.nanoTime() + RECOVERY.toNanos();
            while (unpublished(TenancySql.SHARED_ALIAS) + unpublished(TenancySql.OWN_ALIAS) > 0) {
                assertThat(System.nanoTime()).as("every row sent within %s of Kafka's return", RECOVERY)
                        .isLessThan(deadline);
                for (OutboxRelay relay : relays.relays().values()) {
                    relay.round().block();
                }
            }
            List<ConsumerRecord<String, String>> sent = consumeAll(outage.getBootstrapServers(), TOPIC, 2, WAIT);
            assertThat(sent).extracting(ConsumerRecord::key)
                    .contains(new EventKey("alpha", alphaId).value(), new EventKey(OWN_TENANT, deltaId).value());
            assertThat(sent).filteredOn(record -> record.key().startsWith(OWN_TENANT + ":"))
                    .allSatisfy(record -> assertThat(header(record, CloudEventHeaders.TENANT_ID)).isEqualTo(OWN_TENANT));
        } finally {
            if (relays != null) {
                CountDownLatch stopped = new CountDownLatch(1);
                relays.stop(stopped::countDown);
                assertThat(stopped.await(60, TimeUnit.SECONDS)).as("relays stopped").isTrue();
                relays.destroy();
            }
            if (producer != null) {
                producer.destroy();
            }
            outage.stop();
        }
    }

    /** How many rows of a database's {@code platform.outbox_event} wait to be sent, as the superuser. */
    private static long unpublished(String alias) throws SQLException {
        return outbox(alias, "(published_at IS NULL)::text").stream().filter("true"::equals).count();
    }

    /** The relays as the kit wires them, running in the service's context. */
    @Nested
    @DisplayName("with the relay switched on")
    @TestPropertySource(properties = "elioo.messaging.relay.enabled=true")
    @DirtiesContext
    class Wired {

        @Autowired
        private OutboxRelays relays;

        @Test
        @DisplayName("the relay runs once per database: an alpha change (shared-1) and a delta change (own-1) are both sent")
        void relayRunsOncePerDatabase() {
            UUID alphaId = Ids.newId();
            UUID deltaId = Ids.newId();
            assertThat(relays.relays()).containsOnlyKeys(TenancySql.SHARED_ALIAS, TenancySql.OWN_ALIAS);
            assertThat(relays.isRunning()).isTrue();

            writeChange("alpha", alphaId, "alpha's");
            writeChange("delta", deltaId, "delta's");

            await().atMost(WAIT).untilAsserted(() -> {
                assertThat(outbox(TenancySql.SHARED_ALIAS, "(published_at IS NOT NULL)::text")).containsExactly("true");
                assertThat(outbox(TenancySql.OWN_ALIAS, "(published_at IS NOT NULL)::text")).containsExactly("true");
            });
            assertThat(consumeAll(TOPIC, Integer.MAX_VALUE, Duration.ofSeconds(5))).extracting(ConsumerRecord::key)
                    .contains("alpha:" + alphaId, "delta:" + deltaId);
            await().atMost(WAIT).untilAsserted(() -> {
                assertThat(view("alpha", alphaId)).containsExactly("alpha's");
                assertThat(view(OWN_TENANT, deltaId)).containsExactly("delta's");
            });
        }
    }

    /**
     * A slice's listener in miniature, under tenancy: it applies each record of {@value #TOPIC} to {@code probe_view},
     * named without a schema, in a transaction, so it lands in the schema of the tenant the record's header names
     * ({@code TenantRecordInterceptor} binds it). Every key it is called with is recorded, with the MDC and the tenant it
 * ran with.
     */
    static final class TenantProbeListener {

        static final String TOPIC = "kit.tenant-probe.v1";
        private static final String TABLE = "probe_view";
        private static final List<String> DATA_COLUMNS = List.of("label");

        /** The topic's public view. */
        record Probe(String label) { }

        private final DatabaseClient db;
        private final TransactionalOperator transaction;
        private final JsonMapper mapper;
        private final List<String> keys = new CopyOnWriteArrayList<>();
        private final Map<String, Map<String, String>> mdc = new ConcurrentHashMap<>();
        private final Map<String, String> tenants = new ConcurrentHashMap<>();

        TenantProbeListener(DatabaseClient db, TransactionalOperator transaction, JsonMapper mapper) {
            this.db = db;
            this.transaction = transaction;
            this.mapper = mapper;
        }

        @KafkaListener(topics = TOPIC)
        void onRecord(ConsumerRecord<String, String> record) {
            keys.add(record.key());
            Map<String, String> seen = MDC.getCopyOfContextMap();
            mdc.put(record.key(), seen == null ? Map.of() : Map.copyOf(seen));
            tenants.put(record.key(), TenantContext.current().block().orElse("none"));
            UUID id = EventKey.parse(record.key()).id();
            EventEnvelope<Probe> event = record.value() == null ? null
                    : EventEnvelope.read(mapper, record.value(), Probe.class);
            write(id, event).as(transaction::transactional).block();
        }

        private Mono<Long> write(UUID id, EventEnvelope<Probe> event) {
            if (event == null) {
                return db.sql(ViewSql.removeTombstoned(TABLE)).bind("id", id).fetch().rowsUpdated();
            }
            if (ChangeType.DELETED.value().equals(event.change())) {
                return db.sql(ViewSql.markDeleted(TABLE, DATA_COLUMNS)).bind("id", id)
                        .bind("source_version", event.version()).fetch().rowsUpdated();
            }
            return db.sql(ViewSql.upsert(TABLE, DATA_COLUMNS)).bind("id", id).bind("label", event.data().label())
                    .bind("source_version", event.version()).fetch().rowsUpdated();
        }

        List<String> keys() {
            return keys;
        }

        /** The MDC the listener ran with, by record key. */
        Map<String, Map<String, String>> mdc() {
            return mdc;
        }

        /** The tenant bound where the listener ran, by record key. */
        Map<String, String> tenants() {
            return tenants;
        }
    }

    /** Creates the probe topic and its dead-letter topic, then the listener: its container subscribes to a topic that exists. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Wiring {

        @Bean
        TenantProbeListener tenantProbeListener(DatabaseClient databaseClient, TransactionalOperator transactionalOperator,
                JsonMapper jsonMapper, @Value("${spring.application.name}") String service) {
            ensureTopic(TOPIC, true);
            ensureTopic(TopicName.deadLetter(service, TOPIC), false);
            return new TenantProbeListener(databaseClient, transactionalOperator, jsonMapper);
        }
    }
}
