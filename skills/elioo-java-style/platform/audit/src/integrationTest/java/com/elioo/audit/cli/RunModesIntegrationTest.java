package com.elioo.audit.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.context.WebApplicationContext;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.AuditDatabase;
import com.elioo.audit.RunMode;
import com.elioo.audit.digest.DigestJob;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.AuditEventStore;

import tools.jackson.databind.json.JsonMapper;

/**
 * The export and verify run modes through the real entry point ({@link AuditApplication#launch}), against the
 * real schema: what they write, what they record, and the exit code of each outcome.
 */
@DisplayName("The export and verify run modes")
class RunModesIntegrationTest {

    private static final String STREAM = "appointment.audit.v1:0";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID SUBJECT = UUID.fromString("0198a1b2-0000-7000-8000-000000000001");
    private static final UUID OTHER_SUBJECT = UUID.fromString("0198a1b2-0000-7000-8000-000000000002");

    private static AnnotationConfigApplicationContext seeding;
    private static AuditEventStore store;

    @TempDir
    Path directory;

    @BeforeAll
    static void startSeeding() {
        seeding = new AnnotationConfigApplicationContext(SeedingContext.class);
        store = seeding.getBean(AuditEventStore.class);
    }

    @AfterAll
    static void closeSeeding() {
        seeding.close();
    }

    @BeforeEach
    @AfterEach
    void clear() throws SQLException {
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("TRUNCATE audit.audit_event, audit.audit_dedupe, audit.stream_head, audit.chain_anchor");
            statement.executeUpdate("DROP TRIGGER IF EXISTS refuse_operator ON audit.audit_event");
            statement.executeUpdate("DROP FUNCTION IF EXISTS audit.refuse_operator()");
        }
    }

    @Test
    @DisplayName("export writes the header, the column row and the subject's rows plus its own EXPORT row, recorded once for the operator")
    void exportWritesCsvAndIsAudited() throws IOException, SQLException {
        appendRows(SUBJECT, 3);
        appendRows(OTHER_SUBJECT, 2);
        Path out = directory.resolve("export.csv");

        int code = AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.export=subject:" + SUBJECT,
                "--elioo.audit.operator=ann.operator", "--elioo.audit.out=" + out));

        assertThat(code).isZero();
        List<String> lines = Files.readAllLines(out, StandardCharsets.UTF_8);
        assertThat(lines.get(0)).startsWith("# query: subjectId=" + SUBJECT).contains("; exported at ");
        assertThat(lines.get(1)).startsWith("occurred_at,stream,seq,audit_id,");
        // The three rows, then the export's own row: it is written first, so the file shows it.
        assertThat(lines.subList(2, lines.size())).hasSize(4).allSatisfy(line -> assertThat(line).contains(SUBJECT.toString()));
        assertThat(lines.get(5)).contains(",console,1,").contains(",EXPORT,ann.operator,AUDITOR,");
        assertThat(String.join("\n", lines)).doesNotContain(OTHER_SUBJECT.toString());
        assertThat(listing(directory)).containsExactly("export.csv");

        assertThat(consoleRows("EXPORT")).containsExactly("ann.operator|AUDITOR|" + SUBJECT);
    }

    @Test
    @DisplayName("export without the operator exits 2 naming the argument, and writes no file and no audit row")
    void exportWithoutOperatorExits2() throws SQLException {
        Path out = directory.resolve("export.csv");

        int code = AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.export=subject:" + SUBJECT,
                "--elioo.audit.out=" + out));

        assertThat(code).isEqualTo(2);
        assertThat(listing(directory)).isEmpty();
        assertThat(consoleRows("EXPORT")).isEmpty();
    }

    @Test
    @DisplayName("a bad export kind, id, range or output location exits 2 and writes nothing")
    void badExportKindExits2() throws SQLException {
        Path out = directory.resolve("export.csv");
        List<String[]> bad = List.of(
                new String[] {"--elioo.audit.export=planet:1"},
                new String[] {"--elioo.audit.export=subject:not-a-uuid"},
                new String[] {"--elioo.audit.export=entity:Booking"},
                new String[] {"--elioo.audit.export=entity:Booking:not-a-uuid"},
                new String[] {"--elioo.audit.export=subject:" + SUBJECT, "--elioo.audit.from=yesterday"},
                new String[] {"--elioo.audit.export=subject:" + SUBJECT, "--elioo.audit.from=2026-02-01",
                    "--elioo.audit.to=2026-01-01"},
                new String[] {"--elioo.audit.export=subject:" + SUBJECT, "--elioo.audit.out=" + directory.resolve("no/such/dir/x.csv")});
        for (String[] extra : bad) {
            List<String> args = new ArrayList<>(List.of(extra));
            args.add("--elioo.audit.operator=ann.operator");
            if (args.stream().noneMatch(arg -> arg.startsWith("--elioo.audit.out="))) {
                args.add("--elioo.audit.out=" + out);
            }
            assertThat(AuditApplication.launch(AuditDatabase.runArgs(args.toArray(String[]::new))))
                    .as(String.join(" ", extra)).isEqualTo(2);
        }
        assertThat(listing(directory)).isEmpty();
        assertThat(consoleRows("EXPORT")).isEmpty();
    }

    @Test
    @DisplayName("tenant-export writes the tenant's zip to the file, with its rows and a verification, and records one EXPORT row for the operator")
    void tenantExportRunModeWritesAndAudits() throws Exception {
        for (int i = 1; i <= 3; i++) {
            store.append("acme/" + STREAM, "acme", tenantEvent("acme-booking-" + i));
        }
        store.append("beta/" + STREAM, "beta", tenantEvent("beta-booking-1"));
        Path out = directory.resolve("acme-export.zip");

        int code = AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.tenant-export=acme",
                "--elioo.audit.operator=ann.operator", "--elioo.audit.out=" + out));

        assertThat(code).isZero();
        assertThat(listing(directory)).containsExactly("acme-export.zip");
        java.util.Map<String, String> entries = new java.util.LinkedHashMap<>();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(out.toFile())) {
            for (java.util.zip.ZipEntry entry : java.util.Collections.list(zip.entries())) {
                entries.put(entry.getName(), new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries.keySet()).containsExactly("audit-events.csv", "activity-records.csv", "verification.json",
                "manifest.json");
        assertThat(entries.get("audit-events.csv")).contains("acme-booking-1").contains("acme-booking-3")
                .doesNotContain("beta-booking-1");
        assertThat(JSON.readTree(entries.get("verification.json")).get("intact").booleanValue()).isTrue();
        assertThat(JSON.readTree(entries.get("manifest.json")).get("tenantId").stringValue()).isEqualTo("acme");

        assertThat(consoleRows("EXPORT")).containsExactly("ann.operator|AUDITOR|");
    }

    @Test
    @DisplayName("tenant-export without the operator, with a bad slug, or onto an existing file exits 2, and writes nothing and records nothing")
    void tenantExportNeedsOperator() throws Exception {
        Path out = directory.resolve("acme-export.zip");
        Path existing = Files.writeString(directory.resolve("kept.zip"), "evidence");

        int noOperator = AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.tenant-export=acme",
                "--elioo.audit.out=" + out));
        int badSlug = AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.tenant-export=Not A Slug",
                "--elioo.audit.operator=ann.operator", "--elioo.audit.out=" + out));
        int overwrite = AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.tenant-export=acme",
                "--elioo.audit.operator=ann.operator", "--elioo.audit.out=" + existing));

        assertThat(noOperator).isEqualTo(2);
        assertThat(badSlug).isEqualTo(2);
        assertThat(overwrite).isEqualTo(2);
        assertThat(listing(directory)).containsExactly("kept.zip");
        assertThat(Files.readString(existing)).isEqualTo("evidence");
        assertThat(consoleRows("EXPORT")).isEmpty();
    }

    @Test
    @DisplayName("an existing output file is never overwritten")
    void existingOutputIsRefused() throws IOException {
        Path out = Files.writeString(directory.resolve("export.csv"), "evidence");

        int code = AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.export=subject:" + SUBJECT,
                "--elioo.audit.operator=ann.operator", "--elioo.audit.out=" + out));

        assertThat(code).isEqualTo(2);
        assertThat(Files.readString(out)).isEqualTo("evidence");
    }

    @Test
    @DisplayName("a file that appears at the target while the export is written is never replaced")
    void targetAppearingDuringTheWriteIsNotOverwritten() throws IOException {
        Path out = directory.resolve("export.csv");

        assertThatThrownBy(() -> RunOptions.writeAtomically(out, writer -> {
            writer.write("the export");
            Files.writeString(out, "evidence");
        })).isInstanceOf(IOException.class).hasMessageContaining("--elioo.audit.out");

        assertThat(Files.readString(out)).isEqualTo("evidence");
        assertThat(listing(directory)).containsExactly("export.csv");
    }

    @Test
    @DisplayName("when the self-audit row cannot be written, the run exits 1 and writes no file")
    void exportWithoutItsAuditRowWritesNoFile() throws SQLException {
        appendRows(SUBJECT, 2);
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("""
                    CREATE FUNCTION audit.refuse_operator() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'refused'; END $$""");
            statement.executeUpdate("""
                    CREATE TRIGGER refuse_operator BEFORE INSERT ON audit.audit_event FOR EACH ROW
                    WHEN (NEW.actor = 'refused.operator') EXECUTE FUNCTION audit.refuse_operator()""");
        }
        Path out = directory.resolve("export.csv");

        int code = AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.export=subject:" + SUBJECT,
                "--elioo.audit.operator=refused.operator", "--elioo.audit.out=" + out));

        assertThat(code).isEqualTo(1);
        assertThat(listing(directory)).isEmpty();
    }

    @Test
    @DisplayName("verify on an intact trail exits 0 and prints only the report on stdout")
    void verifyIntactExits0() throws SQLException {
        appendRows(SUBJECT, 4);

        Captured run = captureStdout(() -> AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.verify",
                "--elioo.audit.operator=ann.operator")));

        assertThat(run.code()).isZero();
        assertThat(run.stdout().lines().toList()).hasSize(3)
                .satisfiesExactly(
                        first -> assertThat(first).startsWith("audit verification: INTACT at "),
                        second -> assertThat(second).isEqualTo("appointment.audit.v1:0: ok, 4 rows"),
                        third -> assertThat(third).isEqualTo("console: ok, 1 rows"));
        assertThat(consoleRows("VERIFY")).containsExactly("ann.operator|AUDITOR|");
    }

    @Test
    @DisplayName("verify on an edited row exits 1 and names the stream and the row")
    void verifyBrokenExits1AndNamesTheRow() throws SQLException {
        appendRows(SUBJECT, 4);
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("UPDATE audit.audit_event SET actor = 'someone-else' WHERE stream = '" + STREAM
                    + "' AND seq = 3");
        }

        Captured run = captureStdout(() -> AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.verify",
                "--elioo.audit.operator=ann.operator")));

        assertThat(run.code()).isEqualTo(1);
        assertThat(run.stdout()).contains("audit verification: PROBLEM FOUND")
                .contains(STREAM + ": BROKEN at seq 3, HASH_MISMATCH\n");
    }

    @Test
    @DisplayName("verify with an output file writes the report there, whole, and leaves stdout empty")
    void verifyWritesTheReportToTheFile() throws IOException {
        appendRows(SUBJECT, 2);
        Path out = directory.resolve("report.txt");

        Captured run = captureStdout(() -> AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.verify",
                "--elioo.audit.operator=ann.operator", "--elioo.audit.out=" + out)));

        assertThat(run.code()).isZero();
        assertThat(run.stdout()).isEmpty();
        assertThat(Files.readString(out)).startsWith("audit verification: INTACT at ").contains(STREAM + ": ok, 2 rows\n");
        assertThat(listing(directory)).containsExactly("report.txt");
    }

    @Test
    @DisplayName("verify without the operator exits 2 and prints nothing on stdout")
    void verifyWithoutOperatorExits2() {
        Captured run = captureStdout(() -> AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.verify")));

        assertThat(run.code()).isEqualTo(2);
        assertThat(run.stdout()).isEmpty();
    }

    @Test
    @DisplayName("the export and verify runs start no web server and no Kafka listener, and none of the service's jobs")
    void runModesStartNoListenerAndNoWebServer() {
        for (String mode : new String[] {"--elioo.audit.export=subject:" + SUBJECT, "--elioo.audit.verify"}) {
            try (ConfigurableApplicationContext context = AuditApplication.start(AuditDatabase.runArgs(mode))) {
                assertThat(context).isNotInstanceOf(WebApplicationContext.class);
                assertThat(context.getEnvironment().getProperty("spring.kafka.listener.auto-startup")).isEqualTo("false");
                assertThat(context.getEnvironment().getProperty("spring.liquibase.enabled")).isEqualTo("false");
                assertThat(context.getBeansOfType(DigestJob.class)).isEmpty();
                assertThat(SpringApplication.exit(context)).isEqualTo(2);
            }
        }
    }

    @Test
    @DisplayName("a run-mode property or environment variable cannot make the service run a one-shot runner")
    void propertyCannotStartAOneShotRun() {
        System.setProperty(AuditApplication.RUN_MODE_PROPERTY, RunMode.VERIFY.name());
        try (ConfigurableApplicationContext context = AuditApplication.start(AuditDatabase.runArgs("--server.port=0", "--server.address=127.0.0.1"))) {
            assertThat(context).isInstanceOf(WebApplicationContext.class);
            assertThat(context.getEnvironment().getProperty(AuditApplication.RUN_MODE_PROPERTY)).isEqualTo("SERVICE");
            assertThat(context.getBeansOfType(RunModeRunner.class).values()).extracting(RunModeRunner::mode)
                    .doesNotContain(RunMode.VERIFY, RunMode.EXPORT, RunMode.RETENTION);
            assertThat(SpringApplication.exit(context)).isZero();
        } finally {
            System.clearProperty(AuditApplication.RUN_MODE_PROPERTY);
        }
    }

    @Test
    @DisplayName("a near-miss of a mode flag exits 2 and starts nothing")
    void nearMissExits2() {
        assertThat(AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.migrate=true"))).isEqualTo(2);
        assertThat(AuditApplication.launch(AuditDatabase.runArgs("--elioo.audit.retention"))).isEqualTo(2);
        assertThatThrownBy(() -> AuditApplication.start("--elioo.audit.verify=true"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--elioo.audit.verify");
    }

    private record Captured(int code, String stdout) {
    }

    /** Runs {@code run} with System.out replaced; the run modes log on stderr, so stdout holds only a result. */
    private static Captured captureStdout(Supplier<Integer> run) {
        PrintStream original = System.out;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        try {
            int code = run.get();
            return new Captured(code, bytes.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(original);
        }
    }

    private static List<String> listing(Path directory) {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The console stream's rows of {@code action}, as {@code actor|actor_type|subject_id}. */
    private static List<String> consoleRows(String action) throws SQLException {
        try (Connection connection = AuditDatabase.asRuntime();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT actor || '|' || actor_type || '|' || coalesce(subject_id::text, '')
                     FROM audit.audit_event WHERE stream = 'console' AND action = ? ORDER BY seq""")) {
            statement.setString(1, action);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1));
                }
            }
            return rows;
        }
    }

    private static IncomingAuditEvent tenantEvent(String entityType) {
        return new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", entityType, UUID.randomUUID(), SUBJECT,
                "UPDATED", "user-7", "USER", List.of("patient"), Instant.now().minusSeconds(60), null, null,
                JSON.readTree("{}"), null);
    }

    private static void appendRows(UUID subject, int count) {
        for (int i = 1; i <= count; i++) {
            store.append(STREAM, new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", "Booking",
                    UUID.randomUUID(), subject, "UPDATED", "user-7", "USER", List.of("patient"),
                    Instant.now().minusSeconds(600 - i), "4bf92f3577b34da6a3ce929d0e0e4736", null,
                    JSON.readTree("{\"status\": {\"before\": null, \"after\": \"BOOKED-" + i + "\"}}"), null));
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class SeedingContext {

        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(AuditDatabase.POSTGRES.getJdbcUrl(), AuditDatabase.RUNTIME,
                    AuditDatabase.RUNTIME_PASSWORD);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        JdbcClient jdbcClient(DataSource dataSource) {
            return JdbcClient.create(dataSource);
        }

        @Bean
        AuditEventStore auditEventStore(JdbcClient jdbcClient) {
            return new AuditEventStore(jdbcClient, JsonMapper.builder().build(), Clock.system(ZoneOffset.UTC));
        }
    }
}
