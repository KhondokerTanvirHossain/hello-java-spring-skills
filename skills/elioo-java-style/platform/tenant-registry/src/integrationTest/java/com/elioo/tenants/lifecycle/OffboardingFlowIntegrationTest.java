package com.elioo.tenants.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.elioo.tenants.TenantRegistryApplication;
import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.console.RealmRolesMapper;
import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.flags.FlagsClient;
import com.elioo.tenants.identity.KeycloakAdmin;
import com.elioo.tenants.identity.OverlayRunner;
import com.elioo.tenants.messaging.CommandResult;
import com.elioo.tenants.messaging.MigrationReport;
import com.elioo.tenants.messaging.TenantCommand;
import com.elioo.tenants.support.ContextDatabase;
import com.elioo.tenants.support.DownPort;
import com.elioo.tenants.support.KafkaSupport;
import com.elioo.tenants.support.MutableClock;
import com.elioo.tenants.support.RegistryDatabase;
import com.elioo.tenants.tenant.CommandResultRow;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.NewTenantRequest;
import com.elioo.tenants.tenant.Slug;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantStatus;
import com.elioo.tenants.tenant.TenantStore;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole offboarding flow: the registry's Postgres, one context's Postgres, Kafka, the real steps and listeners. Keycloak
 * and the flags server are mocks, and the clock is the test's, so a grace period of 90 days is one assignment. The engine is
 * driven a step a call ({@code runDue}); a waiting step is made due by moving its time. The services that answer the
 * commands are played by the test, which publishes their results with a plain {@code KafkaTemplate}.
 *
 * <p>The context is closed after the class: its listeners, which stamp what they store with the test's clock (moved
 * up to more than a year ahead), must not read the reports and results of the other classes that start listeners.
 */
@SpringBootTest(classes = TenantRegistryApplication.class)
@TestPropertySource(locations = "classpath:registry-service.properties", properties = {
    "elioo.tenant-registry.audit.enabled=true"})
@Import(OffboardingFlowIntegrationTest.ClockConfiguration.class)
@DirtiesContext
@DisplayName("Offboarding flow")
class OffboardingFlowIntegrationTest {

    private static final String TENANT_TOPIC = "platform.tenant.v1";
    private static final String GROUP = "tenant-registry-offboarding-" + UUID.randomUUID();
    private static final ContextDatabase CONTEXT = new ContextDatabase().start();
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String APPOINTMENT = "appointment";
    private static final String CLINIC = "clinic";
    private static final String AUDIT = "audit";

    static {
        KafkaSupport.ensureTopic(TENANT_TOPIC, true);
        KafkaSupport.ensureTopic(MigrationReport.TOPIC, false);
        KafkaSupport.ensureTopic(TenantCommand.TOPIC, false);
        KafkaSupport.ensureTopic(CommandResult.TOPIC, false);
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

    /** The test's clock replaces the system one wherever a {@link Clock} is injected. */
    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @MockitoBean
    private OverlayRunner overlayRunner;
    @MockitoBean
    private KeycloakAdmin keycloakAdmin;
    @MockitoBean
    private FlagsClient flags;

    @Autowired
    private LifecycleRunner runner;
    @Autowired
    private StepStore steps;
    @Autowired
    private TenantStore tenants;
    @Autowired
    private TenantChange change;
    @Autowired
    private CommandResultStore results;
    @Autowired
    private RegistryProperties settings;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private KafkaTemplate<String, String> kafka;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private MutableClock clock;
    @Autowired
    private JsonMapper mapper;
    @Autowired
    private WebApplicationContext web;

    private MockMvc mvc;

    @BeforeEach
    void prepare() {
        clock.set(Instant.now());
        when(keycloakAdmin.ensureOrganization(anyString(), anyString(), anyString(), anyString())).thenReturn("org-1");
        when(keycloakAdmin.ensureUser(anyString(), anyString(), anyString(), anyString())).thenReturn("user-1");
        mvc = MockMvcBuilders.webAppContextSetup(web).apply(springSecurity()).build();
    }

    // ---- helpers

    private String newId() {
        return "o" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private NewTenantRequest.Offboarding policy(boolean exportRequired, int graceDays, int retentionDays, String audit) {
        return new NewTenantRequest.Offboarding(exportRequired, graceDays, retentionDays, audit);
    }

    private String create(NewTenantRequest.Offboarding offboarding) {
        String id = newId();
        Tenant tenant = new NewTenantRequest(id, "Tenant " + id, List.of("organization"), List.of(), null, null, offboarding, null,
                new Tenant.FirstAdmin("admin", "admin@" + id + ".example.org"), null).toTenant(settings, Clock.systemUTC());
        change.create(tenant, "test");
        return id;
    }

    /** A tenant whose identity and schema exist and that the migrators have already served: active, as if provisioned. */
    private String activeTenant(NewTenantRequest.Offboarding offboarding) {
        String id = create(offboarding);
        run(id, 2);
        jdbc.sql("UPDATE registry.tenant_step SET state = 'done', attempt = 1, attempt_started_at = now(), finished_at = now()"
                + " WHERE tenant_id = :id AND process = 'provision' AND state NOT IN ('done', 'skipped')").param("id", id).update();
        jdbc.sql("UPDATE registry.tenant SET status = 'active' WHERE id = :id").param("id", id).update();
        assertThat(schemaExists(id)).isTrue();
        return id;
    }

    private String offboardingTenant(NewTenantRequest.Offboarding offboarding) {
        String id = activeTenant(offboarding);
        change.offboard(id, "admin");
        return id;
    }

    private void run(String id, int times) {
        for (int i = 0; i < times; i++) {
            runner.runDue(id);
        }
    }

    private void poll(String id) {
        // Due by the test's clock, which is not the database's.
        jdbc.sql("UPDATE registry.tenant_step SET waiting_until = :due WHERE tenant_id = :id AND state = 'waiting'")
                .param("due", java.sql.Timestamp.from(clock.instant().minusSeconds(1))).param("id", id).update();
        runner.runDue(id);
    }

    private StepRow step(String id, String name) {
        return steps.of(id).stream().filter(s -> s.process() == Process.OFFBOARD && s.step().equals(name)).findFirst().orElseThrow();
    }

    private StepState state(String id, String name) {
        return step(id, name).state();
    }

    private TenantStatus tenantStatus(String id) {
        return tenants.get(id).status();
    }

    private Instant startedAt(String id) {
        return tenants.get(id).offboardingStartedAt();
    }

    private UUID commandOf(String id, String stepName) {
        return UUID.fromString(step(id, stepName).detail().get("commandId").asString());
    }

    private List<ConsumerRecord<String, String>> commands(String id) {
        return KafkaSupport.consumeAll(TenantCommand.TOPIC, Duration.ofSeconds(2)).stream()
                .filter(record -> id.equals(record.key())).sorted(Comparator.comparingLong(ConsumerRecord::offset)).toList();
    }

    private void awaitCommands(String id, int count) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(commands(id)).hasSize(count));
    }

    private List<JsonNode> published(String id) {
        return KafkaSupport.consumeAll(TENANT_TOPIC, Duration.ofSeconds(2)).stream()
                .filter(record -> id.equals(record.key())).sorted(Comparator.comparingLong(ConsumerRecord::offset))
                .map(record -> mapper.readTree(record.value())).toList();
    }

    private boolean schemaExists(String id) {
        try (Connection connection = CONTEXT.superuser();
                PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM information_schema.schemata WHERE schema_name = ?")) {
            statement.setString(1, Slug.schema(id));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A service answers a command; returns when the registry has stored the answer. */
    private void answer(UUID command, String id, String kind, String service, String context, String statusText, String error) {
        boolean export = "export".equals(kind) && "succeeded".equals(statusText);
        String json = "{\"commandId\":\"" + command + "\",\"tenantId\":\"" + id + "\",\"kind\":\"" + kind + "\",\"service\":\""
                + service + "\",\"context\":\"" + context + "\",\"status\":\"" + statusText + "\",\"location\":"
                + (export ? "\"file:/exports/" + id + "/" + command + "/" + service + "-" + context + ".zip\"" : "null")
                + ",\"sha256\":" + (export ? "\"" + (AUDIT.equals(service) ? "a" : "b").repeat(64) + "\"" : "null")
                + ",\"bytes\":" + (export ? "2048" : "null") + ",\"error\":" + (error == null ? "null" : "\"" + error + "\"")
                + ",\"at\":\"" + Instant.now() + "\"}";
        kafka.send(CommandResult.TOPIC, id + ":" + service, json);
        await().atMost(WAIT).untilAsserted(() -> assertThat(results.ofCommand(command)).anyMatch(
                row -> row.service().equals(service) && row.context().equals(context) && row.status().equals(statusText)));
    }

    private void answerExport(String id, UUID command) {
        answer(command, id, "export", APPOINTMENT, CLINIC, "succeeded", null);
        answer(command, id, "export", AUDIT, AUDIT, "succeeded", null);
    }

    /** Offboarding to the point where the export is done and the hand-over is waited for. */
    private String awaitingHandOver() {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        answerExport(id, commandOf(id, "export"));
        poll(id);
        run(id, 1);
        assertThat(state(id, "export")).isEqualTo(StepState.DONE);
        assertThat(state(id, "handover")).isEqualTo(StepState.WAITING);
        return id;
    }

    private RequestPostProcessor admin(String username) {
        Jwt jwt = Jwt.withTokenValue("test-token").subject("sub-" + username).claim("preferred_username", username)
                .header("alg", "none").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600))
                .claim("realm_access", Map.of("roles", List.of("platform-admin"))).build();
        return SecurityMockMvcRequestPostProcessors.jwt().jwt(jwt).authorities(new RealmRolesMapper().convert(jwt));
    }

    /** Hands over, then runs the engine from handover up to the grace step. */
    private void handOverAndWaitForGrace(String id) {
        change.handOver(id, "sent by courier", "admin");
        run(id, 1);
        assertThat(state(id, "handover")).isEqualTo(StepState.DONE);
        run(id, 1);
        assertThat(state(id, "grace")).isEqualTo(StepState.WAITING);
    }

    // ---- tests

    @Test
    @DisplayName("the topic says offboarding right after the API call")
    void offboardRefusesTheTenantAtOnce() throws Exception {
        String id = activeTenant(policy(true, 90, 0, "with-data"));

        mvc.perform(post("/api/tenants/" + id + "/offboard").with(admin("bob"))).andExpect(status().isOk());

        await().atMost(WAIT).untilAsserted(() -> assertThat(published(id)).isNotEmpty());
        assertThat(published(id).getLast().get("status").asString()).isEqualTo("offboarding");
    }

    @Test
    @DisplayName("one export command goes out per attempt, and the results are listed with their locations and checksums")
    void exportCommandGoesOutAndResultsAreListed() {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));

        run(id, 1);

        assertThat(state(id, "export")).isEqualTo(StepState.WAITING);
        assertThat(step(id, "export").waitingReason()).isEqualTo("waiting for: appointment/clinic, audit/audit");
        awaitCommands(id, 1);
        UUID command = commandOf(id, "export");
        assertThat(step(id, "export").detail().get("attempt").asInt()).isEqualTo(1);
        JsonNode sent = mapper.readTree(commands(id).getFirst().value());
        assertThat(sent.get("commandId").asString()).isEqualTo(command.toString());
        assertThat(sent.get("kind").asString()).isEqualTo("export");

        answer(command, id, "export", APPOINTMENT, CLINIC, "succeeded", null);
        poll(id);
        assertThat(state(id, "export")).isEqualTo(StepState.WAITING);
        assertThat(step(id, "export").waitingReason()).isEqualTo("waiting for: audit/audit");
        answer(command, id, "export", AUDIT, AUDIT, "succeeded", null);
        poll(id);

        assertThat(state(id, "export")).isEqualTo(StepState.DONE);
        assertThat(commands(id)).hasSize(1);
        List<CommandResultRow> listed = results.of(id);
        assertThat(listed).extracting(CommandResultRow::location).containsExactlyInAnyOrder(
                "file:/exports/" + id + "/" + command + "/appointment-clinic.zip", "file:/exports/" + id + "/" + command + "/audit-audit.zip");
        assertThat(listed).extracting(CommandResultRow::sha256).containsExactlyInAnyOrder("a".repeat(64), "b".repeat(64));
        assertThat(listed).extracting(CommandResultRow::bytes).containsOnly(2048L);
    }

    @Test
    @DisplayName("a failed export stops the step and names the service and context")
    void failedExportStopsWithTheServiceNamed() {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        UUID command = commandOf(id, "export");

        answer(command, id, "export", APPOINTMENT, CLINIC, "failed", "SQLException");
        poll(id);

        assertThat(state(id, "export")).isEqualTo(StepState.FAILED);
        assertThat(step(id, "export").error()).contains("appointment/clinic").contains("SQLException");
        assertThat(state(id, "handover")).isEqualTo(StepState.PENDING);
        assertThat(tenantStatus(id)).isEqualTo(TenantStatus.OFFBOARDING);
    }

    @Test
    @DisplayName("a failed export can be skipped with a reason: 409 unless it failed; then the removal goes on without a hand-over")
    void failedExportCanBeSkipped() throws Exception {
        String id = offboardingTenant(policy(true, 0, 0, "with-data"));
        mvc.perform(post("/api/tenants/" + id + "/export/skip").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"the service is gone\"}")).andExpect(status().isConflict());
        run(id, 1);
        assertThat(state(id, "export")).isEqualTo(StepState.WAITING);
        mvc.perform(post("/api/tenants/" + id + "/export/skip").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"the service is gone\"}")).andExpect(status().isConflict());

        answer(commandOf(id, "export"), id, "export", APPOINTMENT, CLINIC, "failed", "SQLException");
        poll(id);
        assertThat(state(id, "export")).isEqualTo(StepState.FAILED);
        mvc.perform(post("/api/tenants/" + id + "/export/skip").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\" \"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/tenants/" + id + "/export/skip").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"" + "r".repeat(501) + "\"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/tenants/" + id + "/export/skip").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"the service is gone\"}")).andExpect(status().isUnauthorized());
        assertThat(state(id, "export")).isEqualTo(StepState.FAILED);

        mvc.perform(post("/api/tenants/" + id + "/export/skip").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"the service is gone\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("offboarding"));

        assertThat(state(id, "export")).isEqualTo(StepState.SKIPPED);
        assertThat(step(id, "export").error()).isNull();
        assertThat(step(id, "export").detail().get("reason").asString()).contains("the service is gone");
        assertThat(jdbc.sql("SELECT actor || '|' || (detail->>'reason') FROM registry.tenant_history WHERE tenant_id = :id"
                + " AND action = 'EXPORT_SKIPPED'").param("id", id).query(String.class).single()).isEqualTo("bob|the service is gone");
        mvc.perform(post("/api/tenants/" + id + "/export/skip").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"again\"}")).andExpect(status().isConflict());

        run(id, 1);
        assertThat(state(id, "handover")).isEqualTo(StepState.SKIPPED);
        run(id, 1);
        assertThat(state(id, "grace")).isEqualTo(StepState.DONE);
        run(id, 1);
        assertThat(state(id, "drop-database")).isEqualTo(StepState.DONE);
        assertThat(schemaExists(id)).isFalse();
        assertThat(tenants.get(id).handedOverAt()).isNull();
    }

    @Test
    @DisplayName("a retry sends a new command id, and the answers to the first do not count")
    void retrySendsANewCommandId() {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        UUID first = commandOf(id, "export");
        answer(first, id, "export", APPOINTMENT, CLINIC, "failed", "SQLException");
        answer(first, id, "export", AUDIT, AUDIT, "succeeded", null);
        poll(id);
        assertThat(state(id, "export")).isEqualTo(StepState.FAILED);

        change.retry(id, "admin");
        run(id, 1);

        assertThat(step(id, "export").attempt()).isEqualTo(2);
        assertThat(state(id, "export")).isEqualTo(StepState.WAITING);
        UUID second = commandOf(id, "export");
        assertThat(second).isNotEqualTo(first);
        assertThat(step(id, "export").detail().get("attempt").asInt()).isEqualTo(2);
        awaitCommands(id, 2);
        assertThat(commands(id)).extracting(record -> mapper.readTree(record.value()).get("commandId").asString())
                .containsExactly(first.toString(), second.toString());
        poll(id);
        assertThat(step(id, "export").waitingReason()).isEqualTo("waiting for: appointment/clinic, audit/audit");
    }

    @Test
    @DisplayName("an export that is not answered in time fails, naming who has not answered")
    void exportTimesOut() {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        answer(commandOf(id, "export"), id, "export", AUDIT, AUDIT, "succeeded", null);

        clock.advance(settings.exportTimeout().plusMinutes(1));
        poll(id);

        assertThat(state(id, "export")).isEqualTo(StepState.FAILED);
        assertThat(step(id, "export").error()).contains("timed out waiting for: appointment/clinic");
    }

    @Test
    @DisplayName("nothing is removed before the hand-over, however late it is")
    void nothingIsRemovedBeforeHandOver() {
        String id = awaitingHandOver();

        clock.set(startedAt(id).plus(Duration.ofDays(200)));
        poll(id);
        poll(id);

        assertThat(state(id, "handover")).isEqualTo(StepState.WAITING);
        assertThat(state(id, "drop-database")).isEqualTo(StepState.PENDING);
        assertThat(schemaExists(id)).isTrue();
    }

    @Test
    @DisplayName("removal waits for the grace period, then removes the data, identity, flags and audit, in that order")
    void removalWaitsForTheGracePeriod() {
        when(flags.enabled()).thenReturn(true);
        String id = awaitingHandOver();
        when(flags.removeAll(id)).thenReturn(2);
        handOverAndWaitForGrace(id);
        Instant started = startedAt(id);

        clock.set(started.plus(Duration.ofDays(89)));
        poll(id);
        assertThat(state(id, "grace")).isEqualTo(StepState.WAITING);
        assertThat(state(id, "drop-database")).isEqualTo(StepState.PENDING);
        assertThat(schemaExists(id)).isTrue();

        clock.set(started.plus(Duration.ofDays(90)));
        poll(id);
        assertThat(state(id, "grace")).isEqualTo(StepState.DONE);
        assertThat(schemaExists(id)).isTrue();

        run(id, 1);
        assertThat(state(id, "drop-database")).isEqualTo(StepState.DONE);
        assertThat(schemaExists(id)).isFalse();
        verify(keycloakAdmin, never()).deleteOrganization(anyString(), anyString());

        run(id, 1);
        assertThat(state(id, "delete-identity")).isEqualTo(StepState.DONE);
        verify(keycloakAdmin).deleteOrganization(settings.keycloak().sharedRealm(), "org-1");
        verify(flags, never()).removeAll(id);

        run(id, 1);
        assertThat(state(id, "delete-flags")).isEqualTo(StepState.DONE);
        verify(flags).removeAll(id);

        run(id, 1);
        assertThat(state(id, "delete-audit-with-data")).isEqualTo(StepState.WAITING);
        awaitCommands(id, 2);
        assertThat(mapper.readTree(commands(id).getLast().value()).get("kind").asString()).isEqualTo("remove-audit");
        assertThat(state(id, "mark-removed")).isEqualTo(StepState.PENDING);
        assertThat(tenantStatus(id)).isEqualTo(TenantStatus.OFFBOARDING);

        answer(commandOf(id, "delete-audit-with-data"), id, "remove-audit", AUDIT, AUDIT, "succeeded", null);
        poll(id);
        assertThat(state(id, "delete-audit-with-data")).isEqualTo(StepState.DONE);
        run(id, 1);

        assertThat(state(id, "mark-removed")).isEqualTo(StepState.DONE);
        assertThat(tenantStatus(id)).isEqualTo(TenantStatus.REMOVED);
        assertThat(tenants.get(id).removedAt()).isEqualTo(clock.instant());
        await().atMost(WAIT).untilAsserted(() -> assertThat(published(id).getLast().get("status").asString()).isEqualTo("removed"));
        run(id, 1);
        assertThat(state(id, "delete-audit-after-retention")).isEqualTo(StepState.SKIPPED);
    }

    @Test
    @DisplayName("a data retention longer than the grace period delays the removal")
    void dataRetentionLongerThanGraceDelaysRemoval() {
        String id = offboardingTenant(policy(true, 90, 120, "with-data"));
        run(id, 1);
        answerExport(id, commandOf(id, "export"));
        poll(id);
        run(id, 1);
        handOverAndWaitForGrace(id);
        Instant started = startedAt(id);

        clock.set(started.plus(Duration.ofDays(100)));
        poll(id);
        assertThat(state(id, "grace")).isEqualTo(StepState.WAITING);
        clock.set(started.plus(Duration.ofDays(119)));
        poll(id);
        assertThat(state(id, "grace")).isEqualTo(StepState.WAITING);
        assertThat(schemaExists(id)).isTrue();

        clock.set(started.plus(Duration.ofDays(120)));
        poll(id);
        assertThat(state(id, "grace")).isEqualTo(StepState.DONE);
    }

    @Test
    @DisplayName("an audit retention period keeps the audit and removes it a period after removal")
    void auditRetentionPeriodRemovesAuditAfterRemoved() {
        String id = offboardingTenant(policy(true, 90, 0, "P1Y"));
        run(id, 1);
        answerExport(id, commandOf(id, "export"));
        poll(id);
        run(id, 1);
        handOverAndWaitForGrace(id);
        clock.set(startedAt(id).plus(Duration.ofDays(90)));
        poll(id);

        run(id, 4);
        assertThat(state(id, "delete-flags")).isEqualTo(StepState.SKIPPED);
        assertThat(state(id, "delete-audit-with-data")).isEqualTo(StepState.SKIPPED);
        run(id, 1);
        assertThat(tenantStatus(id)).isEqualTo(TenantStatus.REMOVED);
        Instant removedAt = tenants.get(id).removedAt();
        assertThat(removedAt).isNotNull();

        run(id, 1);
        assertThat(state(id, "delete-audit-after-retention")).isEqualTo(StepState.WAITING);
        Instant due = removedAt.atOffset(ZoneOffset.UTC).plus(Period.ofYears(1)).toInstant();
        clock.set(due.minusSeconds(60));
        poll(id);
        assertThat(state(id, "delete-audit-after-retention")).isEqualTo(StepState.WAITING);
        assertThat(commands(id).stream().map(r -> mapper.readTree(r.value()).get("kind").asString())).containsExactly("export");

        clock.set(due);
        poll(id);
        assertThat(state(id, "delete-audit-after-retention")).isEqualTo(StepState.WAITING);
        awaitCommands(id, 2);
        assertThat(mapper.readTree(commands(id).getLast().value()).get("kind").asString()).isEqualTo("remove-audit");
        answer(commandOf(id, "delete-audit-after-retention"), id, "remove-audit", AUDIT, AUDIT, "succeeded", null);
        poll(id);

        assertThat(state(id, "delete-audit-after-retention")).isEqualTo(StepState.DONE);
        assertThat(tenantStatus(id)).isEqualTo(TenantStatus.REMOVED);
    }

    @Test
    @DisplayName("without a required export, the export and the hand-over are skipped and no command goes out")
    void noExportRequiredSkipsExportAndHandover() {
        String id = offboardingTenant(policy(false, 0, 0, "with-data"));

        run(id, 3);

        assertThat(state(id, "export")).isEqualTo(StepState.SKIPPED);
        assertThat(state(id, "handover")).isEqualTo(StepState.SKIPPED);
        assertThat(state(id, "grace")).isEqualTo(StepState.DONE);
        assertThat(commands(id)).isEmpty();
    }

    @Test
    @DisplayName("a tenant whose provisioning failed is offboarded: the steps that find nothing do nothing")
    void offboardingFromFailedProvisioningCleansUp() {
        when(keycloakAdmin.ensureOrganization(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("identity provider is down"));
        String id = create(policy(true, 0, 0, "with-data"));
        run(id, 1);
        assertThat(steps.of(id).stream().filter(s -> s.step().equals("identity")).findFirst().orElseThrow().state())
                .isEqualTo(StepState.FAILED);

        change.offboard(id, "admin");
        run(id, 9);
        assertThat(state(id, "delete-audit-with-data")).isEqualTo(StepState.WAITING);
        answer(commandOf(id, "delete-audit-with-data"), id, "remove-audit", AUDIT, AUDIT, "succeeded", null);
        poll(id);
        run(id, 1);

        assertThat(state(id, "export")).isEqualTo(StepState.SKIPPED);
        assertThat(state(id, "handover")).isEqualTo(StepState.SKIPPED);
        assertThat(state(id, "grace")).isEqualTo(StepState.DONE);
        assertThat(state(id, "drop-database")).isEqualTo(StepState.DONE);
        assertThat(state(id, "delete-identity")).isEqualTo(StepState.DONE);
        assertThat(state(id, "delete-audit-with-data")).isEqualTo(StepState.DONE);
        assertThat(tenantStatus(id)).isEqualTo(TenantStatus.REMOVED);
        assertThat(commands(id)).hasSize(1);
        assertThat(header(commands(id).getFirst(), "ce_type")).isNotNull();
    }

    @Test
    @DisplayName("a tenant offboarded from provisioning after migrate began is exported: a migrator may hold its data")
    void offboardingAfterMigrateBeganExports() {
        String id = create(policy(true, 90, 0, "with-data"));
        run(id, 2);
        jdbc.sql("UPDATE registry.tenant_step SET attempt = 1, attempt_started_at = now() WHERE tenant_id = :id"
                + " AND process = 'provision' AND step = 'migrate'").param("id", id).update();
        change.offboard(id, "admin");

        run(id, 1);

        assertThat(state(id, "export")).isEqualTo(StepState.WAITING);
        awaitCommands(id, 1);
    }

    @Test
    @DisplayName("the removed record is kept as proof, with its removal time, and nothing of it is left in the context database")
    void removedRecordIsKeptAsProof() throws Exception {
        String id = offboardingTenant(policy(false, 0, 0, "with-data"));
        run(id, 7);
        answer(commandOf(id, "delete-audit-with-data"), id, "remove-audit", AUDIT, AUDIT, "succeeded", null);
        poll(id);
        run(id, 2);
        assertThat(tenantStatus(id)).isEqualTo(TenantStatus.REMOVED);

        mvc.perform(get("/api/tenants/" + id).with(admin("bob"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenant.status").value("removed"))
                .andExpect(jsonPath("$.data.tenant.removedAt").isNotEmpty());

        assertThat(schemaExists(id)).isFalse();
        assertThat(tenants.find(id)).isPresent();
        await().atMost(WAIT).untilAsserted(() -> assertThat(published(id).getLast().get("status").asString()).isEqualTo("removed"));
        assertThat(KafkaSupport.consumeAll(TENANT_TOPIC, Duration.ofSeconds(2))).filteredOn(record -> id.equals(record.key()))
                .allSatisfy(record -> assertThat(record.value()).isNotNull());
    }

    @Test
    @DisplayName("the hand-over is 409 unless the step is waiting; then it records who and when, and wakes the step")
    void handoverIs409WhenNotWaiting() throws Exception {
        String active = activeTenant(policy(true, 90, 0, "with-data"));
        mvc.perform(post("/api/tenants/" + active + "/handover").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"x\"}")).andExpect(status().isConflict());
        assertThatThrown(() -> change.handOver(active, null, "bob"));

        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        mvc.perform(post("/api/tenants/" + id + "/handover").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"x\"}")).andExpect(status().isConflict());
        assertThat(tenants.get(id).handedOverAt()).isNull();

        String waiting = awaitingHandOver();
        mvc.perform(post("/api/tenants/" + waiting + "/handover").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"" + "n".repeat(501) + "\"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/tenants/" + waiting + "/handover").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"handed over by courier\"}")).andExpect(status().isOk());

        assertThat(tenants.get(waiting).handedOverAt()).isNotNull();
        assertThat(jdbc.sql("SELECT handed_over_by FROM registry.tenant WHERE id = :id").param("id", waiting).query(String.class).single())
                .isEqualTo("bob");
        assertThat(jdbc.sql("SELECT detail->>'note' FROM registry.tenant_history WHERE tenant_id = :id AND action = 'handed-over'")
                .param("id", waiting).query(String.class).single()).isEqualTo("handed over by courier");
        assertThat(state(waiting, "handover")).isEqualTo(StepState.PENDING);
        run(waiting, 1);
        assertThat(state(waiting, "handover")).isEqualTo(StepState.DONE);
        mvc.perform(post("/api/tenants/" + waiting + "/handover").with(admin("bob")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"again\"}")).andExpect(status().isConflict());
    }

    private static void assertThatThrown(Runnable call) {
        org.assertj.core.api.Assertions.assertThatThrownBy(call::run).isInstanceOf(AppException.class);
    }

    @Test
    @DisplayName("each command on the topic matches the contract's schema, with the slug as key and the tenant header")
    void commandMatchesTheContractSchema() throws Exception {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        awaitCommands(id, 1);
        Schema schema = schema("/tenancy/platform.tenant-command.v1.schema.json");

        for (ConsumerRecord<String, String> record : commands(id)) {
            assertThat(schema.validate(record.value(), InputFormat.JSON)).isEmpty();
            assertThat(record.key()).isEqualTo(id);
            assertThat(header(record, "tenant-id")).isEqualTo(id);
            assertThat(header(record, "ce_type")).isEqualTo("platform.tenant-command.export");
            assertThat(header(record, "ce_source")).isEqualTo("/tenant-registry");
            String commandId = mapper.readTree(record.value()).get("commandId").asString();
            assertThat(commandId.charAt(14)).isEqualTo('7');
        }

        Schema resultSchema = schema("/tenancy/platform.tenant-command-result.v1.schema.json");
        assertThat(resultSchema.validate("{\"tenantId\":\"x\"}", InputFormat.JSON)).isNotEmpty();
        assertThat(CommandResult.parse("{\"commandId\":\"" + commandOf(id, "export") + "\",\"tenantId\":\"" + id
                + "\",\"kind\":\"export\",\"service\":\"audit\",\"context\":\"audit\",\"status\":\"failed\",\"location\":null,"
                + "\"sha256\":null,\"bytes\":null,\"error\":\"exists\",\"at\":\"2026-12-09T10:00:00Z\"}").succeeded()).isFalse();
    }

    private Schema schema(String path) throws Exception {
        try (InputStream in = getClass().getResourceAsStream(path)) {
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a result that is invalid or for an unknown tenant is counted and skipped, and the next result is read")
    void invalidAndUnknownResultsAreCountedAndSkipped() {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        UUID command = commandOf(id, "export");
        double before = meters.counter("registry.results.invalid").count();

        RecordMetadata invalid = kafka.send(CommandResult.TOPIC, id + ":x",
                "{\"tenantId\":\"" + id + "\",\"secret\":\"do-not-log\"}").join().getRecordMetadata();
        // The barrier is the group's committed offset, not the counter: the listener returned, so the count is final.
        await().atMost(WAIT).until(() -> handled(invalid));
        assertThat(meters.counter("registry.results.invalid").count()).isEqualTo(before + 1);

        RecordMetadata unknown = kafka.send(CommandResult.TOPIC, "nobody:audit", "{\"commandId\":\"" + command + "\",\"tenantId\":\"nobody-" + newId()
                + "\",\"kind\":\"export\",\"service\":\"audit\",\"context\":\"audit\",\"status\":\"failed\",\"location\":null,"
                + "\"sha256\":null,\"bytes\":null,\"error\":\"X\",\"at\":\"" + Instant.now() + "\"}").join().getRecordMetadata();
        await().atMost(WAIT).until(() -> handled(unknown));
        assertThat(meters.counter("registry.results.invalid").count()).isEqualTo(before + 2);

        answer(command, id, "export", AUDIT, AUDIT, "succeeded", null);
        assertThat(meters.counter("registry.results.invalid").count()).isEqualTo(before + 2);
        assertThat(results.ofCommand(command)).hasSize(1);
    }

    @Test
    @DisplayName("an answer that names another tenant, or another kind, than its command is refused and counted")
    void answerIsBoundToItsCommandsTenantAndKind() throws Exception {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        String other = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        UUID command = commandOf(id, "export");
        double before = meters.counter("registry.results.invalid").count();

        // Another tenant's id on this tenant's command: it would settle the command and show its location on the other page.
        RecordMetadata otherTenant = kafka.send(CommandResult.TOPIC, other + ":audit", "{\"commandId\":\"" + command
                + "\",\"tenantId\":\"" + other + "\",\"kind\":\"export\",\"service\":\"audit\",\"context\":\"audit\","
                + "\"status\":\"succeeded\",\"location\":\"file:/exports/elsewhere.zip\",\"sha256\":\"" + "c".repeat(64)
                + "\",\"bytes\":1,\"error\":null,\"at\":\"" + Instant.now() + "\"}").join().getRecordMetadata();
        await().atMost(WAIT).until(() -> handled(otherTenant));
        RecordMetadata otherKind = kafka.send(CommandResult.TOPIC, id + ":audit", "{\"commandId\":\"" + command
                + "\",\"tenantId\":\"" + id + "\",\"kind\":\"remove-audit\",\"service\":\"audit\",\"context\":\"audit\","
                + "\"status\":\"succeeded\",\"location\":null,\"sha256\":null,\"bytes\":null,\"error\":null,\"at\":\""
                + Instant.now() + "\"}").join().getRecordMetadata();
        await().atMost(WAIT).until(() -> handled(otherKind));

        assertThat(meters.counter("registry.results.invalid").count()).isEqualTo(before + 2);
        assertThat(results.ofCommand(command)).isEmpty();
        assertThat(results.of(id)).isEmpty();
        assertThat(results.of(other)).isEmpty();
        poll(id);
        assertThat(state(id, "export")).isEqualTo(StepState.WAITING);

        answerExport(id, command);
        poll(id);
        assertThat(state(id, "export")).isEqualTo(StepState.DONE);
    }

    @Test
    @DisplayName("an audit answer of failed after a succeeded one for the same command leaves the success in place")
    void laterFailureNeverReplacesASuccess() {
        String id = offboardingTenant(policy(true, 90, 0, "with-data"));
        run(id, 1);
        UUID command = commandOf(id, "export");
        answer(command, id, "export", AUDIT, AUDIT, "succeeded", null);

        RecordMetadata failed = kafka.send(CommandResult.TOPIC, id + ":audit", "{\"commandId\":\"" + command + "\",\"tenantId\":\"" + id
                + "\",\"kind\":\"export\",\"service\":\"audit\",\"context\":\"audit\",\"status\":\"failed\",\"location\":null,"
                + "\"sha256\":null,\"bytes\":null,\"error\":\"exists\",\"at\":\"" + Instant.now().plusSeconds(5) + "\"}")
                .join().getRecordMetadata();
        // The barrier: the registry's group committed past the failed record, so its listener returned. A counter
        // another record could move is no barrier.
        await().atMost(WAIT).until(() -> handled(failed));
        answer(command, id, "export", APPOINTMENT, CLINIC, "succeeded", null);

        assertThat(results.ofCommand(command)).filteredOn(row -> row.service().equals(AUDIT)).singleElement()
                .satisfies(row -> assertThat(row.status()).isEqualTo("succeeded"));
        poll(id);
        assertThat(state(id, "export")).isEqualTo(StepState.DONE);
    }

    /**
     * True once the registry's group has committed an offset past {@code sent} on its partition: ack mode record commits
     * a record's offset only after its listener returned, so the record was handled. No other record can make it true.
     */
    private static boolean handled(RecordMetadata sent) throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                KafkaSupport.KAFKA.getBootstrapServers()))) {
            OffsetAndMetadata committed = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata()
                    .get(30, TimeUnit.SECONDS).get(new TopicPartition(sent.topic(), sent.partition()));
            return committed != null && committed.offset() > sent.offset();
        }
    }
}
