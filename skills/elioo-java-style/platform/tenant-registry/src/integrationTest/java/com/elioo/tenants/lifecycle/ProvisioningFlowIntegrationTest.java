package com.elioo.tenants.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.TenantRegistryApplication;
import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.identity.KeycloakAdmin;
import com.elioo.tenants.identity.OverlayRunner;
import com.elioo.tenants.messaging.MigrationReport;
import com.elioo.tenants.messaging.MigrationReports;
import com.elioo.tenants.support.ContextDatabase;
import com.elioo.tenants.support.DownPort;
import com.elioo.tenants.support.KafkaSupport;
import com.elioo.tenants.support.RegistryDatabase;
import com.elioo.tenants.tenant.NewTenantRequest;
import com.elioo.tenants.tenant.Slug;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantStatus;
import com.elioo.tenants.tenant.TenantStore;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole provisioning flow: the registry's Postgres, one context's Postgres (two services on the context {@code clinic})
 * and Kafka, with the real steps and listener. Only the Keycloak calls are mocked, and the flags server is off. The engine
 * is driven one step a call ({@code runDue}); a waiting step is made due by moving its time, so no test sleeps for a poll.
 * The migrators are played by the test, which publishes their reports with a plain {@code KafkaTemplate}.
 *
 * <p>The context is closed after the class: its listeners must not read the reports of the other classes that start
 * listeners (each in a group of its own, each writing the same registry database).
 */
@SpringBootTest(classes = TenantRegistryApplication.class)
@TestPropertySource(locations = "classpath:registry-service.properties", properties = {
    "elioo.tenant-registry.contexts.clinic.services=appointment,billing",
    // Short pauses, so a test can make the database fail a dozen times in a few seconds.
    "elioo.tenant-registry.listener-retry.first-pause=50ms",
    "elioo.tenant-registry.listener-retry.longest-pause=200ms"})
@DirtiesContext
@DisplayName("Provisioning flow")
class ProvisioningFlowIntegrationTest {

    private static final String TENANT_TOPIC = "platform.tenant.v1";
    private static final String APPOINTMENT = "appointment";
    private static final String BILLING = "billing";
    /** Each context of the run reads the reports in a group of its own: the other test that starts a listener must not share them. */
    private static final String GROUP = "tenant-registry-flow-" + UUID.randomUUID();
    private static final ContextDatabase CONTEXT = new ContextDatabase().start();
    private static final Duration WAIT = Duration.ofSeconds(30);

    static {
        KafkaSupport.ensureTopic(TENANT_TOPIC, true);
        KafkaSupport.ensureTopic(MigrationReport.TOPIC, false);
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("REGISTRY_DB_URL", RegistryDatabase.POSTGRES::getJdbcUrl);
        registry.add("REGISTRY_DB_USER", () -> RegistryDatabase.RUNTIME);
        registry.add("REGISTRY_DB_PASSWORD", () -> RegistryDatabase.RUNTIME_PASSWORD);
        registry.add("REGISTRY_JWT_ISSUER_URI", () -> DownPort.url() + "/realms/platform");
        registry.add("MESSAGING_ENABLED", () -> "true");
        registry.add("KAFKA_BOOTSTRAP_SERVERS", KafkaSupport.KAFKA::getBootstrapServers);
        registry.add("spring.kafka.consumer.group-id", () -> GROUP);
        registry.add("elioo.tenant-registry.databases.main.url", CONTEXT::jdbcUrl);
        registry.add("elioo.tenant-registry.databases.main.username", () -> ContextDatabase.PROVISIONER);
        registry.add("elioo.tenant-registry.databases.main.password", () -> ContextDatabase.PROVISIONER_PASSWORD);
    }

    @AfterAll
    static void stopContext() {
        CONTEXT.close();
    }

    @MockitoBean
    private OverlayRunner overlayRunner;
    @MockitoBean
    private KeycloakAdmin keycloakAdmin;
    @MockitoSpyBean
    private MigrationReports reports;

    @Autowired
    private LifecycleRunner runner;
    @Autowired
    private StepStore steps;
    @Autowired
    private TenantStore tenants;
    @Autowired
    private TenantChange change;
    @Autowired
    private RegistryProperties settings;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private KafkaTemplate<String, String> kafka;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private TransactionTemplate tx;
    @Autowired
    private JsonMapper mapper;

    @BeforeEach
    void mockKeycloak() {
        when(keycloakAdmin.ensureOrganization(anyString(), anyString(), anyString(), anyString())).thenReturn("org-1");
        when(keycloakAdmin.ensureUser(anyString(), anyString(), anyString(), anyString())).thenReturn("user-1");
    }

    // ---- helpers

    /** A tenant in organization mode, so the mocked identity calls are all the identity and seed-admin steps need. */
    private String newTenant() {
        String id = "f" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Tenant tenant = new NewTenantRequest(id, "Tenant " + id, List.of("organization"), List.of(), null, null, null, null,
                new Tenant.FirstAdmin("admin", "admin@" + id + ".example.org"), null).toTenant(settings, Clock.systemUTC());
        change.create(tenant, "test");
        return id;
    }

    private void run(String id, int times) {
        for (int i = 0; i < times; i++) {
            runner.runDue(id);
        }
    }

    /** identity, database, migrate: the tenant is published and the migrate step waits. */
    private String waitingForMigrators() {
        String id = newTenant();
        run(id, 3);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.WAITING);
        return id;
    }

    private StepRow step(String id, String name) {
        return steps.of(id).stream().filter(s -> s.step().equals(name)).findFirst().orElseThrow();
    }

    /** Makes a waiting step due and gives the engine one look at the tenant. */
    private void poll(String id) {
        jdbc.sql("UPDATE registry.tenant_step SET waiting_until = now() - interval '1 second' WHERE tenant_id = :id AND state = 'waiting'")
                .param("id", id).update();
        runner.runDue(id);
    }

    private static String report(String id, String service, String status, String error, Instant at) {
        return "{\"tenantId\":\"" + id + "\",\"service\":\"" + service + "\",\"context\":\"clinic\",\"status\":\"" + status
                + "\",\"error\":" + (error == null ? "null" : "\"" + error + "\"") + ",\"at\":\"" + at + "\"}";
    }

    /**
     * Publishes the report and waits until the registry has read it: every report of a tenant has the tenant's key, so they
     * share a partition and are read in order, and a marker report of a service nobody expects, sent after it, is read last.
     */
    private void send(String id, String service, String status, String error, Instant at) {
        post(id, report(id, service, status, error, at.truncatedTo(ChronoUnit.MILLIS)));
        awaitRead(id);
    }

    private void post(String id, String value) {
        kafka.send(MigrationReport.TOPIC, id, value);
    }

    private void awaitRead(String id) {
        String marker = "marker-" + UUID.randomUUID().toString().substring(0, 8);
        post(id, report(id, marker, "succeeded", null, Instant.now()));
        await().atMost(WAIT).untilAsserted(() -> assertThat(stored(id, marker)).isNotNull());
    }

    private Instant stored(String id, String service) {
        return jdbc.sql("SELECT reported_at FROM registry.migration_report WHERE tenant_id = :id AND service = :service")
                .param("id", id).param("service", service).query((rs, row) -> rs.getTimestamp(1).toInstant())
                .optional().orElse(null);
    }

    private void sendBoth(String id, Instant at) {
        send(id, APPOINTMENT, "succeeded", null, at);
        send(id, BILLING, "succeeded", null, at);
    }

    private TenantStatus status(String id) {
        return tenants.get(id).status();
    }

    private List<JsonNode> published(String id) {
        return KafkaSupport.consumeAll(TENANT_TOPIC, Duration.ofSeconds(2)).stream()
                .filter(record -> id.equals(record.key())).sorted(java.util.Comparator.comparingLong(ConsumerRecord::offset))
                .map(record -> mapper.readTree(record.value())).toList();
    }

    private void awaitPublished(String id, int count) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(published(id)).hasSizeGreaterThanOrEqualTo(count));
    }

    private boolean schemaExists(String id) throws SQLException {
        try (Connection connection = CONTEXT.superuser();
                PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM information_schema.schemata WHERE schema_name = ?")) {
            statement.setString(1, Slug.schema(id));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /** Provisions the tenant to the end: the migrators report, and every later step runs. */
    private String activeTenant() {
        String id = waitingForMigrators();
        sendBoth(id, Instant.now());
        poll(id);
        run(id, 3);
        assertThat(status(id)).isEqualTo(TenantStatus.ACTIVE);
        return id;
    }

    // ---- tests

    @Test
    @DisplayName("the tenant is published as provisioning only after its schemas exist")
    void publishesProvisioningOnlyAfterSchemasExist() throws Exception {
        String id = newTenant();

        run(id, 1);
        assertThat(published(id)).isEmpty();
        run(id, 1);
        assertThat(schemaExists(id)).isTrue();
        assertThat(published(id)).isEmpty();
        run(id, 1);

        awaitPublished(id, 1);
        assertThat(published(id).getFirst().get("status").asString()).isEqualTo("provisioning");
        assertThat(schemaExists(id)).isTrue();
    }

    @Test
    @DisplayName("the tenant becomes active after every service of the context has reported")
    void tenantBecomesActiveAfterEveryContextReports() {
        String id = waitingForMigrators();

        send(id, APPOINTMENT, "succeeded", null, Instant.now());
        poll(id);
        assertThat(status(id)).isEqualTo(TenantStatus.PROVISIONING);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.WAITING);
        assertThat(step(id, "migrate").waitingReason()).isEqualTo("waiting for: billing/clinic");

        send(id, BILLING, "succeeded", null, Instant.now());
        poll(id);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.DONE);
        run(id, 3);

        assertThat(step(id, "seed-flags").state()).isEqualTo(StepState.SKIPPED);
        assertThat(step(id, "seed-admin").state()).isEqualTo(StepState.DONE);
        assertThat(step(id, "activate").state()).isEqualTo(StepState.DONE);
        assertThat(status(id)).isEqualTo(TenantStatus.ACTIVE);
        await().atMost(WAIT).untilAsserted(() -> assertThat(published(id).getLast().get("status").asString()).isEqualTo("active"));
    }

    @Test
    @DisplayName("a failed report leaves the tenant provisioning, with the error on the step")
    void failedReportLeavesProvisioningWithError() {
        String id = waitingForMigrators();

        send(id, APPOINTMENT, "failed", "SQLException", Instant.now());
        poll(id);

        StepRow migrate = step(id, "migrate");
        assertThat(migrate.state()).isEqualTo(StepState.FAILED);
        assertThat(migrate.error()).contains("migration failed: appointment/clinic: SQLException");
        assertThat(status(id)).isEqualTo(TenantStatus.PROVISIONING);
    }

    @Test
    @DisplayName("a report received after the attempt began counts though a migrator's slow clock stamped it a little before")
    void reportFromASlightlySlowClockCounts() {
        String id = waitingForMigrators();
        Instant start = step(id, "migrate").attemptStartedAt();

        sendBoth(id, start.minusSeconds(2));
        poll(id);

        assertThat(step(id, "migrate").state()).isEqualTo(StepState.DONE);
    }

    @Test
    @DisplayName("a retry publishes again and ignores the reports of the earlier attempt")
    void retryRepublishesAndIgnoresReportsFromTheEarlierAttempt() {
        String id = waitingForMigrators();
        send(id, APPOINTMENT, "failed", "SQLException", Instant.now());
        poll(id);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.FAILED);
        awaitPublished(id, 1);

        change.retry(id, "test");
        run(id, 1);
        StepRow second = step(id, "migrate");
        assertThat(second.attempt()).isEqualTo(2);
        assertThat(second.state()).isEqualTo(StepState.WAITING);
        await().atMost(WAIT).untilAsserted(() -> assertThat(published(id).stream()
                .filter(event -> "provisioning".equals(event.get("status").asString()))).hasSize(2));

        // Reports from before the second attempt began do not count, even a success of each service.
        Instant before = second.attemptStartedAt().minusSeconds(60);
        send(id, APPOINTMENT, "succeeded", null, before);
        send(id, BILLING, "succeeded", null, before);
        poll(id);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.WAITING);
        assertThat(step(id, "migrate").waitingReason()).isEqualTo("waiting for: appointment/clinic, billing/clinic");

        // Reports from after it do.
        Instant after = second.attemptStartedAt().plusSeconds(1);
        send(id, APPOINTMENT, "succeeded", null, after);
        send(id, BILLING, "succeeded", null, after);
        poll(id);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.DONE);
        assertThat(step(id, "migrate").attempt()).isEqualTo(2);
    }

    @Test
    @DisplayName("reports from before the attempt began, failed or not, do not settle it")
    void reportFromAnEarlierAttemptIsIgnored() {
        String id = waitingForMigrators();
        Instant earlier = step(id, "migrate").attemptStartedAt().minusSeconds(3600);

        send(id, APPOINTMENT, "failed", "SQLException", earlier);
        send(id, BILLING, "succeeded", null, earlier);
        poll(id);

        StepRow migrate = step(id, "migrate");
        assertThat(migrate.state()).isEqualTo(StepState.WAITING);
        assertThat(migrate.waitingReason()).isEqualTo("waiting for: appointment/clinic, billing/clinic");
    }

    @Test
    @DisplayName("the step fails once the timeout has passed, naming who has not reported")
    void timeoutFailsTheStep() {
        String id = waitingForMigrators();
        // The attempt began longer ago than migration-timeout (15 minutes).
        jdbc.sql("UPDATE registry.tenant_step SET attempt_started_at = now() - interval '1 hour' WHERE tenant_id = :id AND step = 'migrate'")
                .param("id", id).update();
        poll(id);

        StepRow migrate = step(id, "migrate");
        assertThat(migrate.state()).isEqualTo(StepState.FAILED);
        assertThat(migrate.error()).contains("timed out waiting for: appointment/clinic, billing/clinic");
    }

    @Test
    @DisplayName("a failed report of an active tenant suspends it, with the reason")
    void failedReportForActiveTenantSuspendsIt() {
        String id = activeTenant();

        send(id, BILLING, "failed", "SQLException", Instant.now());

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(id)).isEqualTo(TenantStatus.SUSPENDED));
        assertThat(tenants.get(id).statusReason()).isEqualTo("migration failed: billing/clinic");
        await().atMost(WAIT).untilAsserted(() -> assertThat(published(id).getLast().get("status").asString()).isEqualTo("suspended"));
        assertThat(jdbc.sql("SELECT actor FROM registry.tenant_history WHERE tenant_id = :id AND action = 'suspended'")
                .param("id", id).query(String.class).single()).isEqualTo("system:migrator");
    }

    @Test
    @DisplayName("a repeated or later success never resumes a suspended tenant")
    void duplicateSuccessDoesNotResumeASuspendedTenant() {
        String id = activeTenant();
        Instant failedAt = Instant.now();
        send(id, BILLING, "failed", "SQLException", failedAt);
        await().atMost(WAIT).untilAsserted(() -> assertThat(status(id)).isEqualTo(TenantStatus.SUSPENDED));

        // The same failure again changes nothing, and a success from before it is older than what is stored.
        post(id, report(id, BILLING, "failed", "SQLException", failedAt.truncatedTo(ChronoUnit.MILLIS)));
        post(id, report(id, BILLING, "succeeded", null, failedAt.minusSeconds(1).truncatedTo(ChronoUnit.MILLIS)));
        awaitRead(id);
        // A newer success replaces the stored report and still resumes nothing.
        Instant laterAt = Instant.now();
        send(id, BILLING, "succeeded", null, laterAt);
        send(id, BILLING, "succeeded", null, laterAt);
        assertThat(stored(id, BILLING)).isEqualTo(laterAt.truncatedTo(ChronoUnit.MILLIS));

        assertThat(jdbc.sql("SELECT status FROM registry.migration_report WHERE tenant_id = :id AND service = 'billing'")
                .param("id", id).query(String.class).single()).isEqualTo("succeeded");
        assertThat(status(id)).isEqualTo(TenantStatus.SUSPENDED);
        assertThat(jdbc.sql("SELECT count(*) FROM registry.tenant_history WHERE tenant_id = :id AND action IN ('suspended', 'resumed')")
                .param("id", id).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    @DisplayName("a report stamped in the future is stored as received, so later reports and attempts are not blocked by it")
    void futureReportIsClampedAndLaterReportsStillWin() {
        String id = waitingForMigrators();
        Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS);

        send(id, APPOINTMENT, "succeeded", null, tomorrow);
        assertThat(stored(id, APPOINTMENT)).isBeforeOrEqualTo(Instant.now());

        // A real report after it replaces it.
        send(id, APPOINTMENT, "failed", "SQLException", Instant.now());
        assertThat(jdbc.sql("SELECT status FROM registry.migration_report WHERE tenant_id = :id AND service = 'appointment'")
                .param("id", id).query(String.class).single()).isEqualTo("failed");
        poll(id);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.FAILED);

        // The next attempt still waits for a fresh report from each service.
        change.retry(id, "test");
        run(id, 1);
        poll(id);
        assertThat(step(id, "migrate").attempt()).isEqualTo(2);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.WAITING);
        assertThat(step(id, "migrate").waitingReason()).isEqualTo("waiting for: appointment/clinic, billing/clinic");
    }

    @Test
    @DisplayName("a failed report that lands after migrate is done stops the activation")
    void failedReportBetweenMigrateAndActivateFailsActivate() {
        String id = waitingForMigrators();
        sendBoth(id, Instant.now());
        poll(id);
        assertThat(step(id, "migrate").state()).isEqualTo(StepState.DONE);

        send(id, BILLING, "failed", "SQLException", Instant.now());
        run(id, 3);

        StepRow activate = step(id, "activate");
        assertThat(activate.state()).isEqualTo(StepState.FAILED);
        assertThat(activate.error()).contains("migration failed: billing/clinic: SQLException");
        assertThat(status(id)).isEqualTo(TenantStatus.PROVISIONING);
    }

    @Test
    @DisplayName("a failed report is kept, without an error, when the tenant was suspended meanwhile")
    void failedReportIsKeptWhenTheTenantIsSuspendedConcurrently() throws Exception {
        String id = activeTenant();

        tx.executeWithoutResult(status -> {
            jdbc.sql("SELECT id FROM registry.tenant WHERE id = :id FOR UPDATE").param("id", id).query(String.class).single();
            post(id, report(id, BILLING, "failed", "SQLException", Instant.now().truncatedTo(ChronoUnit.MILLIS)));
            // The listener has stored the report and waits for the tenant's row lock.
            await().atMost(WAIT).until(() -> lockWaiters() > 0);
            change.suspend(id, "maintenance", "admin");
        });
        awaitRead(id);

        assertThat(status(id)).isEqualTo(TenantStatus.SUSPENDED);
        assertThat(tenants.get(id).statusReason()).isEqualTo("maintenance");
        assertThat(jdbc.sql("SELECT status FROM registry.migration_report WHERE tenant_id = :id AND service = 'billing'")
                .param("id", id).query(String.class).single()).isEqualTo("failed");
    }

    /** Other sessions of the registry's database that wait for a lock (the listener and the test share the login). */
    private int lockWaiters() {
        return jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'"
                        + " AND pid <> pg_backend_pid()").query(Integer.class).single();
    }

    @Test
    @DisplayName("a report whose write meets an unavailable database waits for it, past Spring's ten tries, and is stored")
    void reportOutlastsADatabaseOutage() {
        String id = activeTenant();
        AtomicInteger failures = new AtomicInteger();
        doAnswer(invocation -> {
            MigrationReport report = invocation.getArgument(0);
            if (report.tenantId().equals(id) && report.service().equals(BILLING) && failures.getAndIncrement() < 12) {
                throw new TransientDataAccessResourceException("the database is failing over");
            }
            return invocation.callRealMethod();
        }).when(reports).upsert(any(), any());

        send(id, BILLING, "failed", "SQLException", Instant.now());

        assertThat(failures.get()).isEqualTo(13);
        assertThat(jdbc.sql("SELECT status FROM registry.migration_report WHERE tenant_id = :id AND service = 'billing'")
                .param("id", id).query(String.class).single()).isEqualTo("failed");
        assertThat(status(id)).isEqualTo(TenantStatus.SUSPENDED);
    }

    @Test
    @DisplayName("a report that fails for another reason is skipped after 3 attempts, counted, and the next one is read")
    void poisonReportIsSkippedAfterThreeAttempts() {
        String id = activeTenant();
        double before = meters.counter("registry.listener.skipped", "topic", MigrationReport.TOPIC).count();
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            MigrationReport report = invocation.getArgument(0);
            if (report.tenantId().equals(id) && report.service().equals(BILLING)) {
                attempts.incrementAndGet();
                throw new IllegalStateException("a bug");
            }
            return invocation.callRealMethod();
        }).when(reports).upsert(any(), any());

        send(id, BILLING, "failed", "SQLException", Instant.now());

        assertThat(attempts.get()).isEqualTo(3);
        assertThat(meters.counter("registry.listener.skipped", "topic", MigrationReport.TOPIC).count()).isEqualTo(before + 1);
        assertThat(status(id)).isEqualTo(TenantStatus.ACTIVE);
    }

    @Test
    @DisplayName("a value that is no report is counted and skipped, and the next report is read")
    void invalidReportIsCountedAndSkipped() {
        String id = waitingForMigrators();
        double before = meters.counter("registry.reports.invalid").count();

        post(id, "{\"tenantId\":\"" + id + "\",\"secret\":\"do-not-log\"}");
        await().atMost(WAIT).untilAsserted(() -> assertThat(meters.counter("registry.reports.invalid").count()).isEqualTo(before + 1));

        send(id, APPOINTMENT, "succeeded", null, Instant.now());
        assertThat(stored(id, APPOINTMENT)).isNotNull();
        assertThat(meters.counter("registry.reports.invalid").count()).isEqualTo(before + 1);
    }
}
