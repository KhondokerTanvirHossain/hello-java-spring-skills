package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.core.messaging.CloudEventHeaders;
import com.elioo.appointment.core.messaging.EventKey;
import com.elioo.appointment.core.messaging.TopicName;
import com.elioo.appointment.core.migrate.MigrationPlan;
import com.elioo.appointment.core.migrate.SingleSchemaMigrationPlan;
import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.tenancy.RemovedTenantException;
import com.elioo.appointment.core.tenancy.TenantDatabases;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantMigrationPlan;
import com.elioo.appointment.core.tenancy.TenantRoutingConnectionFactory;
import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;
import com.elioo.appointment.integration.security.TestJwts;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Identity-only tenancy (P51, R20, for P52): with {@code elioo.tenancy.isolation=rls} the service keeps the tenant
 * directory, readiness and admission, and has no placements: no pool per database, no routing
 * {@code ConnectionFactory}, no tenant transaction manager, and a migrate run applies the master changelog
 * ({@link SingleSchemaMigrationPlan}), not the tenant schemas. A tenant with no placement for this context is
 * admitted; an unknown tenant is still not ready (R3) and a suspended one still refused. The tenants come from the test
 * directory file. The servlet stack's test of the same name asks the same questions.
 *
 * <p>The Kafka interceptor holds with no placements too: a record of a tenant the directory does not hold waits in place
 * ({@code TENANT_NOT_READY}, retried) and is applied once the directory has it, never written under a tenant the service
 * does not know; a removed tenant's goes to the dead-letter topic at once. Its listener, {@link KeyListener}, records the
 * tenant bound for each record and writes nothing.
 *
 * <p>The settings are an identity-only service's (R20): no platform database, the service's own outbox and idempotency
 * tables. A service built with {@code isolation=rls} has them already; one built with {@code schema} runs this test too,
 * with the tenant data path's settings undone here, which {@code TenancyStartupCheck} would refuse with {@code rls}.
 */
@DisplayName("Identity-only tenancy (isolation=rls)")
@Import({TenantProbeRoute.class, RlsIsolationIntegrationTest.Wiring.class})
@TestPropertySource(properties = {
    "elioo.tenancy.isolation=rls",
    "elioo.tenancy.platform-database=",
    "elioo.messaging.outbox-table=appointment.outbox_event",
    "elioo.idempotency.table=appointment.idempotency_key",
    "elioo.tenancy.directory.source=file",
    "elioo.tenancy.directory.file=classpath:tenancy/test-tenants.json",
    "elioo.test.context=rls-isolation"
})
class RlsIsolationIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TENANT_PATH = TenantProbeRoute.TENANT_PATH;
    private static final String TOPIC = KeyListener.TOPIC;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final long SEND_SECONDS = 10;

    /** A migrate run's settings: the class's own, as command-line arguments. */
    private static final Map<String, String> IDENTITY_ONLY = Map.of(
            "elioo.tenancy.isolation", "rls",
            "elioo.tenancy.platform-database", "",
            "elioo.messaging.outbox-table", "appointment.outbox_event",
            "elioo.idempotency.table", "appointment.idempotency_key",
            "elioo.tenancy.directory.source", "file",
            "elioo.tenancy.directory.file", "classpath:tenancy/test-tenants.json");

    @Autowired
    private ApplicationContext context;

    @Autowired
    private TenantDirectory directory;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private KeyListener listener;

    @Value("${spring.application.name}")
    private String service;

    @BeforeEach
    void unplacedTenant() {
        directory.apply("unplaced", """
                {"id": "unplaced", "status": "active", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"another-context": {"database": "shared-1", "schema": "t_unplaced"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """);
    }

    @Test
    @DisplayName("starts without placements: no tenant pools or routing; a migrate run's plan is the one-schema plan, which has nothing to watch")
    void rlsIsolationStartsWithoutPlacements() throws IOException {
        assertThat(context.getBeanNamesForType(TenantDatabases.class)).as("tenant pools").isEmpty();
        assertThat(context.getBeanNamesForType(TenantRoutingConnectionFactory.class))
                .as("routing ConnectionFactory").isEmpty();
        assertThat(context.getBeanNamesForType(TenantMigrationPlan.class)).as("tenant migrate plan").isEmpty();

        // watch, not deploy: the plan is asked before anything is applied, so this holds in a service built with
        // isolation=schema too, whose master changelog the tenancy layer removed (deploy is the next test's).
        PlanRecorder recorder = new PlanRecorder();
        List<Integer> exits = new CopyOnWriteArrayList<>();
        SpringApplication application = MigrateRun.application(exits::add,
                started -> started.addApplicationListener(recorder));
        try (Socket broker = heldPort();
                ConfigurableApplicationContext run = application.run(MigrateRun.arguments(
                        Map.of(TenancySql.SHARED_ALIAS, TenancySql.databaseOf(TenancySql.SHARED_ALIAS)),
                        List.of(addressOf(broker)), "watch", IDENTITY_ONLY))) {
            assertThat(run).isNotNull();
        }

        assertThat(recorder.plans).as("the migrate run's MigrationPlan")
                .containsExactly(SingleSchemaMigrationPlan.class);
        assertThat(recorder.tenantPlans).as("TenantMigrationPlan beans in the migrate run").containsExactly(0);
        assertThat(exits).as("watch with nothing to watch: a usage error, as without tenancy").containsExactly(2);
    }

    @Test
    @DisabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
            disabledReason = "A service that places tenants has no master changelog (the layer's REMOVES): deploy migrates its tenant schemas")
    @DisplayName("deploy applies the master changelog to a fresh database as the migrator's login and exits 0")
    void rlsDeployAppliesTheMasterChangelog() throws SQLException, IOException {
        String database = TenancySql.migratorDatabase("rls_deploy");
        List<Integer> exits = new CopyOnWriteArrayList<>();
        try (Socket broker = heldPort();
                ConfigurableApplicationContext run = MigrateRun.application(exits::add, started -> { })
                        .run(MigrateRun.arguments(Map.of(TenancySql.SHARED_ALIAS, database), List.of(addressOf(broker)),
                                "deploy", IDENTITY_ONLY))) {
            assertThat(run).isNotNull();
        }

        assertThat(exits).as("the deploy's exit").containsExactly(0);
        assertThat(TenancySql.appliedChangesets(database)).as("the changesets deploy applied")
                .isNotEmpty()
                .isEqualTo(TenancySql.appliedChangesets(TenancySql.databaseOf(TenancySql.SHARED_ALIAS)));
        assertThat(TenancySql.tableOwners(database, TenancySql.CONTEXT)).as("the service's tables and their owner")
                .containsEntry("idempotency_key", TenancySql.MIGRATOR_LOGIN)
                .containsEntry("outbox_event", TenancySql.MIGRATOR_LOGIN)
                .allSatisfy((table, owner) -> assertThat(owner).as(table).isEqualTo(TenancySql.MIGRATOR_LOGIN));
    }

    @Test
    @DisplayName("an active tenant with no placement for this context is admitted, and bound for the handler")
    void tenantWithoutPlacementIsAdmitted() {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(
                        TestJwts.tenantToken("user-a", "unplaced", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenant").isEqualTo("unplaced");
    }

    @Test
    @DisplayName("a tenant the directory does not hold is still 503 TENANT_NOT_READY (R3)")
    void unknownTenantIsStillNotReady() {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(
                        TestJwts.tenantToken("user-a", "ghost", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Retry-After", "5")
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("TENANT_NOT_READY");
    }

    @Test
    @DisplayName("a suspended tenant is still 403 TENANT_SUSPENDED")
    void suspendedIsStill403() {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "gamma", "realm", "KIT-A")))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("TENANT_SUSPENDED");
    }

    /** A tenant record with no placement, as an identity-only service reads one. */
    private void tenant(String id, String status) {
        directory.apply(id, """
                {"id": "%s", "status": "%s", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(id, status));
    }

    /** Sends {@code tenant}'s change of {@code id}, keyed {@code <tenant>:<id>}, with its {@code tenant-id} header. */
    private String send(String tenant, UUID id) {
        String key = new EventKey(tenant, id).value();
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, key, "{}");
        record.headers().add(CloudEventHeaders.ID, Ids.newId().toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add(CloudEventHeaders.TENANT_ID, tenant.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
        return key;
    }

    private double retries(String kind) {
        return meterRegistry.get("elioo.messaging.retries").tag("kind", kind).counter().count();
    }

    @Test
    @DisplayName("a record of a tenant the directory does not hold waits in place (TENANT_NOT_READY), its listener never run, then is applied in that tenant once the directory holds it")
    void unknownTenantRecordWaitsUntilTheDirectoryHoldsIt() {
        double transientRetries = retries("transient");

        String key = send("kappa", Ids.newId());

        await().atMost(WAIT).until(() -> retries("transient") > transientRetries);
        assertThat(listener.tenants()).as("never written under a tenant the service does not know").doesNotContainKey(key);

        tenant("kappa", "active");

        await().atMost(Duration.ofSeconds(90)).untilAsserted(() ->
                assertThat(listener.tenants()).containsEntry(key, "kappa"));
    }

    @Test
    @DisplayName("a record of a tenant the directory holds as removed goes to the dead-letter topic at once, never retried in place")
    void removedTenantRecordGoesToDlt() {
        tenant("lambda", "removed");
        String deadLetters = TopicName.deadLetter(service, TOPIC);
        double transientRetries = retries("transient");
        double poisonRetries = retries("poison");

        String key = send("lambda", Ids.newId());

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
        assertThat(listener.tenants()).as("the listener never ran").doesNotContainKey(key);
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** A loopback port that never listens, held until closed (GUIDE §11): a broker that is down, and no other process. */
    private static Socket heldPort() throws IOException {
        Socket held = new Socket();
        held.bind(new InetSocketAddress("127.0.0.1", 0));
        return held;
    }

    private static String addressOf(Socket held) {
        return "127.0.0.1:" + held.getLocalPort();
    }

    /**
     * A listener of a service topic in miniature: it records each record's key with the tenant bound on its thread
     * ({@code TenantRecordInterceptor} binds it), and writes nothing. Its own topic and group.
     */
    static final class KeyListener {

        static final String TOPIC = "kit.tenant-rls-probe.v1";

        private final Map<String, String> tenants = new ConcurrentHashMap<>();

        @KafkaListener(topics = TOPIC, groupId = "kit-tenant-rls-probe")
        void onRecord(ConsumerRecord<String, String> record) {
            tenants.put(record.key(), TenantContext.current().block().orElse("none"));
        }

        Map<String, String> tenants() {
            return tenants;
        }
    }

    /** Creates the probe topic and its dead-letter topic, then the listener: its container subscribes to a topic that exists. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Wiring {

        @Bean
        KeyListener rlsKeyListener(@Value("${spring.application.name}") String service) {
            ensureTopic(TOPIC, true);
            ensureTopic(TopicName.deadLetter(service, TOPIC), false);
            return new KeyListener();
        }
    }

    /** What the migrate run's context holds once refreshed: its plan's class and how many tenant plans it defines. */
    private static final class PlanRecorder implements ApplicationListener<ContextRefreshedEvent> {

        private final List<Class<?>> plans = new CopyOnWriteArrayList<>();
        private final List<Integer> tenantPlans = new CopyOnWriteArrayList<>();

        @Override
        public void onApplicationEvent(ContextRefreshedEvent event) {
            ApplicationContext refreshed = event.getApplicationContext();
            plans.add(refreshed.getBean(MigrationPlan.class).getClass());
            tenantPlans.add(refreshed.getBeanNamesForType(TenantMigrationPlan.class).length);
        }
    }
}
