package com.elioo.audit.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.ConfigurableApplicationContext;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.AuditDatabase;
import com.elioo.audit.adapter.in.messaging.TenantCommandListener;
import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.core.messaging.ResultSender;
import com.elioo.audit.ingest.ActivityRecord;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.ActivityQueries;
import com.elioo.audit.store.ActivityStore;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.AuditQueries;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tenant export, end to end (T§5.6 step 2, T§5.7, R4, R5): the registry's {@code export} command answered by the
 * listener, the zip written to a {@code file:} destination, what is in it and how it verifies. The broker is not
 * involved: the listener is the service's own, and the answers are caught where they would be sent.
 */
@DisplayName("Tenant export")
class TenantExportIntegrationTest {

    private static final String ACME = "texp-acme";
    private static final String BETA = "texp-beta";
    private static final String BROKEN = "texp-broken";
    private static final String SNAP = "texp-snap";
    private static final String WATCHED = "texp-watched";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static ConfigurableApplicationContext context;
    private static Path exports;
    private static Schema resultSchema;
    private static final List<Sent> SENT = new ArrayList<>();
    private static TenantCommandListener listener;

    private record Sent(String topic, String key, JsonNode value) {
    }

    @BeforeAll
    static void start() throws Exception {
        exports = Files.createTempDirectory("tenant-exports");
        try (InputStream in = TenantExportIntegrationTest.class
                .getResourceAsStream("/tenancy/platform.tenant-command-result.v1.schema.json")) {
            resultSchema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        context = AuditApplication.start(AuditDatabase.runArgs("--server.port=0", "--server.address=127.0.0.1", "--AUDIT_CONSOLE_ENABLED=false",
                "--AUDIT_TENANCY_ENABLED=true", "--AUDIT_TENANT_ISSUER_BASE_URI=http://idp.invalid/realms/",
                "--AUDIT_TENANT_EXPORT_DESTINATION=" + exports.toUri()));
        ResultSender sender = (topic, key, value) -> SENT.add(new Sent(topic, key, JSON.readTree(value)));
        listener = new TenantCommandListener(JSON, context.getBean(TenantRemoval.class), context.getBean(TenantExport.class),
                new TenantCommandResults(sender, JSON, context.getBean(Clock.class)));
        seed(ACME, 3, 2);
        seed(BETA, 2, 1);
        seed(BROKEN, 3, 0);
        // The broken tenant's second row is edited behind the chain's back.
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("UPDATE audit.audit_event SET action = 'EDITED' WHERE stream = '" + BROKEN
                    + "/appointment.audit.v1:0' AND seq = 2");
        }
    }

    @AfterAll
    static void stop() throws SQLException {
        context.close();
        // The database is shared with the other classes: the edited chain must not stay for their verifications.
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("DELETE FROM audit.audit_event WHERE stream LIKE 'texp-%'");
            statement.executeUpdate("DELETE FROM audit.stream_head WHERE stream LIKE 'texp-%'");
            statement.executeUpdate("DELETE FROM audit.activity_record WHERE tenant_id LIKE 'texp-%'");
        }
    }

    private static void seed(String tenant, int events, int activity) {
        AuditEventStore store = context.getBean(AuditEventStore.class);
        for (int i = 1; i <= events; i++) {
            store.append(tenant + "/appointment.audit.v1:0", tenant, new IncomingAuditEvent(UUID.randomUUID(),
                    "appointment", "1.4.0", "Booking", UUID.randomUUID(), UUID.randomUUID(), "UPDATED", "user-" + tenant,
                    "USER", List.of("patient"), Instant.now().minusSeconds(100 - i), null, null,
                    JSON.readTree("{\"status\": {\"before\": null, \"after\": \"OF-" + tenant + "-" + i + "\"}}"), null));
        }
        List<ActivityRecord> records = new ArrayList<>();
        for (int i = 0; i < activity; i++) {
            records.add(new ActivityRecord(Instant.now().minusSeconds(60 + i), "user-of-" + tenant, "GET", "/appointments",
                    200, 12, null, "10.0.0.1", "1.0", "ios", "gateway-0"));
        }
        context.getBean(ActivityStore.class).insertAll(records, Collections.nCopies(records.size(), tenant));
    }

    private static JsonNode export(String tenant, UUID command) {
        int before = SENT.size();
        listener.onCommand(new ConsumerRecord<>("platform.tenant-command.v1", 0, 1, tenant, """
                {"commandId":"%s","tenantId":"%s","kind":"export","at":"2026-12-09T08:00:00Z"}""".formatted(command, tenant)));
        assertThat(SENT).hasSize(before + 1);
        Sent answer = SENT.getLast();
        assertThat(answer.topic()).isEqualTo("platform.tenant-command-result.v1");
        assertThat(answer.key()).isEqualTo(tenant + ":audit");
        assertThat(resultSchema.validate(answer.value().toString(), InputFormat.JSON)).isEmpty();
        return answer.value();
    }

    private static Path zipOf(String tenant, UUID command) {
        return exports.resolve(tenant).resolve(command.toString()).resolve("audit-audit.zip");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Map<String, byte[]> entries(Path zip) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipFile file = new ZipFile(zip.toFile())) {
            for (ZipEntry entry : Collections.list(file.entries())) {
                try (InputStream in = file.getInputStream(entry)) {
                    entries.put(entry.getName(), in.readAllBytes());
                }
            }
        }
        return entries;
    }

    @Test
    @DisplayName("an export command writes <slug>/<commandId>/audit-audit.zip and answers with its location, sha256 and size")
    void exportCommandWritesTheZipAndReportsIt() throws Exception {
        UUID command = UUID.randomUUID();

        JsonNode result = export(ACME, command);

        Path zip = zipOf(ACME, command);
        assertThat(zip).isRegularFile();
        assertThat(result.get("status").stringValue()).isEqualTo("succeeded");
        assertThat(result.get("kind").stringValue()).isEqualTo("export");
        assertThat(result.get("service").stringValue()).isEqualTo("audit");
        assertThat(result.get("context").stringValue()).isEqualTo("audit");
        assertThat(result.get("commandId").stringValue()).isEqualTo(command.toString());
        assertThat(result.get("location").stringValue()).isEqualTo(zip.toUri().toString());
        assertThat(result.get("sha256").stringValue()).isEqualTo(sha256(Files.readAllBytes(zip)));
        assertThat(result.get("bytes").longValue()).isEqualTo(Files.size(zip));
        assertThat(result.get("error").isNull()).isTrue();
        try (var files = Files.list(zip.getParent())) {
            assertThat(files.map(file -> file.getFileName().toString())).containsExactly("audit-audit.zip");
        }
    }

    @Test
    @DisplayName("the zip holds only the tenant's rows, a verification that says intact, and a manifest whose hashes match")
    void zipHoldsRowsVerificationAndManifest() throws Exception {
        UUID command = UUID.randomUUID();
        export(ACME, command);

        Map<String, byte[]> zip = entries(zipOf(ACME, command));

        assertThat(zip.keySet()).containsExactly("audit-events.csv", "activity-records.csv", "verification.json",
                "manifest.json");
        List<String> events = Arrays.asList(new String(zip.get("audit-events.csv"), StandardCharsets.UTF_8).split("\r\n"));
        assertThat(events.getFirst()).startsWith("occurred_at,stream,seq,audit_id,");
        assertThat(events.subList(1, events.size())).hasSize(3)
                .allSatisfy(line -> assertThat(line).contains(ACME + "/appointment.audit.v1:0").doesNotContain(BETA));
        assertThat(String.join("\n", events)).contains("OF-" + ACME + "-1").contains("OF-" + ACME + "-3");
        List<String> activity = Arrays.asList(new String(zip.get("activity-records.csv"), StandardCharsets.UTF_8)
                .split("\r\n"));
        assertThat(activity.getFirst()).startsWith("occurred_at,");
        assertThat(activity.subList(1, activity.size())).hasSize(2)
                .allSatisfy(line -> assertThat(line).contains("user-of-" + ACME).doesNotContain(BETA));

        JsonNode verification = JSON.readTree(zip.get("verification.json"));
        assertThat(verification.get("intact").booleanValue()).isTrue();
        assertThat(verification.get("verifiedAt").stringValue()).isNotBlank();
        assertThat(verification.get("streams")).hasSize(1);
        JsonNode stream = verification.get("streams").get(0);
        assertThat(stream.get("stream").stringValue()).isEqualTo(ACME + "/appointment.audit.v1:0");
        assertThat(stream.get("rows").longValue()).isEqualTo(3);
        assertThat(stream.get("firstBrokenSeq").isNull()).isTrue();
        assertThat(stream.get("problem").isNull()).isTrue();
        assertThat(stream.get("removal").isNull()).as("a stream not removed").isTrue();

        JsonNode manifest = JSON.readTree(zip.get("manifest.json"));
        assertThat(manifest.get("tenantId").stringValue()).isEqualTo(ACME);
        assertThat(manifest.get("service").stringValue()).isEqualTo("audit");
        assertThat(manifest.get("context").stringValue()).isEqualTo("audit");
        assertThat(manifest.get("commandId").stringValue()).isEqualTo(command.toString());
        assertThat(Instant.parse(manifest.get("createdAt").stringValue())).isNotNull();
        JsonNode files = manifest.get("files");
        assertThat(files).hasSize(3);
        Map<String, Long> rows = Map.of("audit-events.csv", 3L, "activity-records.csv", 2L, "verification.json", 1L);
        for (JsonNode file : files) {
            String name = file.get("name").stringValue();
            assertThat(file.get("sha256").stringValue()).as(name).isEqualTo(sha256(zip.get(name)));
            assertThat(file.get("rows").longValue()).as(name).isEqualTo(rows.get(name));
        }
    }

    @Test
    @DisplayName("a broken chain is exported as broken: the result is still succeeded, and verification.json says intact:false")
    void brokenChainIsExportedAsBroken() throws Exception {
        UUID command = UUID.randomUUID();

        JsonNode result = export(BROKEN, command);

        assertThat(result.get("status").stringValue()).isEqualTo("succeeded");
        JsonNode verification = JSON.readTree(entries(zipOf(BROKEN, command)).get("verification.json"));
        assertThat(verification.get("intact").booleanValue()).isFalse();
        JsonNode stream = verification.get("streams").get(0);
        assertThat(stream.get("firstBrokenSeq").longValue()).isEqualTo(2);
        assertThat(stream.get("problem").stringValue()).isEqualTo("HASH_MISMATCH");
    }

    @Test
    @DisplayName("a digest that no longer parses is in verification.json as DIGEST_SIGNATURE_INVALID, and the export is"
            + " not intact: the tenant's streams may be among those it named")
    void rejectedDigestMakesTheExportNotIntact() throws Exception {
        Path garbled = AuditDatabase.DIGESTS.resolve("audit-heads-20000101T000000Z.json");
        Files.writeString(garbled, "{\"createdAt\": \"not a digest");
        UUID command = UUID.randomUUID();
        try {
            export(ACME, command);
        } finally {
            // The directory is shared with the other classes' runs: the bad digest must not stay for their verifications.
            Files.delete(garbled);
        }

        JsonNode verification = JSON.readTree(entries(zipOf(ACME, command)).get("verification.json"));
        assertThat(verification.get("intact").booleanValue()).isFalse();
        Map<String, String> problems = new LinkedHashMap<>();
        verification.get("streams").forEach(stream -> problems.put(stream.get("stream").stringValue(),
                stream.get("problem").isNull() ? null : stream.get("problem").stringValue()));
        assertThat(problems).containsEntry(ACME + "/appointment.audit.v1:0", null)
                .containsEntry(garbled.getFileName().toString(), "DIGEST_SIGNATURE_INVALID");
    }

    @Test
    @DisplayName("an export never overwrites: the same command again fails with exists, and the first zip is untouched")
    void exportNeverOverwrites() throws Exception {
        UUID command = UUID.randomUUID();
        export(ACME, command);
        byte[] first = Files.readAllBytes(zipOf(ACME, command));

        JsonNode again = export(ACME, command);

        assertThat(again.get("status").stringValue()).isEqualTo("failed");
        assertThat(again.get("error").stringValue()).isEqualTo("exists");
        assertThat(again.get("location").isNull()).isTrue();
        assertThat(Files.readAllBytes(zipOf(ACME, command))).isEqualTo(first);
        try (var files = Files.list(zipOf(ACME, command).getParent())) {
            assertThat(files.map(file -> file.getFileName().toString())).containsExactly("audit-audit.zip");
        }
    }

    @Test
    @DisplayName("verification.json certifies the CSVs it ships with: each stream's rows equal its CSV rows although a row is appended during the export")
    void verificationCertifiesTheExportedRows() throws Exception {
        seed(SNAP, 2, 1);
        ChainVerifier verifier = Mockito.spy(context.getBean(ChainVerifier.class));
        Mockito.doAnswer(call -> {
            Object verified = call.callRealMethod();
            appendTo(SNAP, 99);
            return verified;
        }).when(verifier).verifyTenantSnapshot(SNAP);
        TenantExport racing = new TenantExport(context.getBean(AuditQueries.class), context.getBean(ActivityQueries.class),
                verifier, context.getBean(ConsoleAuditor.class), context.getBean(ExportDestination.class), JSON,
                context.getBean(Clock.class));
        Path target = exports.resolve("snap-" + UUID.randomUUID() + ".zip");

        racing.exportTo(SNAP, target);

        Map<String, byte[]> zip = entries(target);
        long csvRows = new String(zip.get("audit-events.csv"), StandardCharsets.UTF_8).split("\r\n").length - 1L;
        JsonNode verification = JSON.readTree(zip.get("verification.json"));
        long verifiedRows = 0;
        for (JsonNode stream : verification.get("streams")) {
            verifiedRows += stream.get("rows").longValue();
        }
        assertThat(verification.get("intact").booleanValue()).isTrue();
        assertThat(csvRows).isEqualTo(verifiedRows).isEqualTo(2);
        assertThat(new String(zip.get("audit-events.csv"), StandardCharsets.UTF_8)).doesNotContain("OF-late-99");
    }

    @Test
    @DisplayName("the tenant's console stream is part of its export: who read the tenant's data is in the events CSV and"
            + " verified; the registry's own EXPORT row is not, it is the platform's")
    void tenantsConsoleStreamIsExported() throws Exception {
        seed(WATCHED, 1, 0);
        context.getBean(ConsoleAuditor.class).record(ConsoleAuditor.Action.SEARCH, WATCHED, "watched-auditor",
                List.of("auditor"), null, Map.of("tenant", WATCHED));
        UUID command = UUID.randomUUID();

        export(WATCHED, command);

        Map<String, byte[]> zip = entries(zipOf(WATCHED, command));
        String events = new String(zip.get("audit-events.csv"), StandardCharsets.UTF_8);
        assertThat(events).contains(WATCHED + "/console").contains("watched-auditor").doesNotContain("system:tenant-registry");
        JsonNode verification = JSON.readTree(zip.get("verification.json"));
        assertThat(verification.get("intact").booleanValue()).isTrue();
        List<String> streams = new ArrayList<>();
        verification.get("streams").forEach(stream -> streams.add(stream.get("stream").stringValue()));
        assertThat(streams).containsExactlyInAnyOrder(WATCHED + "/appointment.audit.v1:0", WATCHED + "/console");
    }

    private static void appendTo(String tenant, int n) {
        context.getBean(AuditEventStore.class).append(tenant + "/appointment.audit.v1:0", tenant,
                new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", "Booking", UUID.randomUUID(),
                        UUID.randomUUID(), "UPDATED", "user-" + tenant, "USER", List.of("patient"), Instant.now(), null,
                        null, JSON.readTree("{\"status\": {\"before\": null, \"after\": \"OF-late-" + n + "\"}}"),
                        null));
    }

    @Test
    @DisplayName("the export is recorded as a console row for the registry, with the tenant and the command")
    void exportIsRecorded() throws Exception {
        UUID command = UUID.randomUUID();
        export(BETA, command);

        try (Connection runtime = AuditDatabase.asRuntime();
             var statement = runtime.prepareStatement("""
                     SELECT actor FROM audit.audit_event WHERE stream = 'console' AND action = 'EXPORT'
                     AND changes -> 'query' -> 'after' ->> 'commandId' = ?""")) {
            statement.setString(1, command.toString());
            try (var rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("system:tenant-registry");
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
