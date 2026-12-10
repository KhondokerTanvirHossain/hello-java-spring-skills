package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tenant export on the reactive stack (P51, R21; plan 2 R4, R5): {@code --elioo.export=<slug>} writes the tenant's schema
 * of this service's context as {@code <slug>/<commandId>/<service>-<context>.zip} (one {@code <table>.csv} per table,
 * Liquibase's excluded, and {@code manifest.json}) and exits 0; a watch answers {@code kind:"export"} commands on
 * {@code platform.tenant-command.v1} with one result on {@code platform.tenant-command-result.v1}. Each test runs the
 * real application ({@link SpringApplication}, the run's lazy context, the Kafka directory source) against a database of
 * its own, where alpha and beta are placed and each has rows in {@code tenant_probe}, and {@code ref} and {@code platform}
 * hold a row each; omega is placed in another context only. Topics are the test's own on the messaging test base's
 * broker. The servlet stack's test of the same name asks the same questions.
 */
@DisplayName("Tenant export")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
class TenantExportIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String CONTEXT = TenancySql.CONTEXT;
    private static final String SERVICE = TenancySql.SERVICE;
    private static final String SHARED = TenancySql.SHARED_ALIAS;
    private static final String ZIP = SERVICE + "-" + CONTEXT + ".zip";
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final Duration START = Duration.ofSeconds(90);
    private static final long SEND_SECONDS = 10;
    private static final UUID ALPHA_ONE = UUID.fromString("0193a4b2-0000-7000-8000-000000000001");
    private static final UUID ALPHA_TWO = UUID.fromString("0193a4b2-0000-7000-8000-000000000002");
    private static final UUID BETA_ONE = UUID.fromString("0193a4b2-0000-7000-8000-000000000003");
    private static final Schema RESULT = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
                    registry -> registry.schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()))
            .getSchema(read("/tenancy/platform.tenant-command-result.v1.schema.json"));
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * MinIO, pinned by tag (A11), as the audit service's digest test runs it: the upstream images are no longer published
     * to a public registry; this is the last Bitnami build, kept frozen under bitnamilegacy. Started by the one test that
     * needs it.
     */
    private static final GenericContainer<?> MINIO = new GenericContainer<>("bitnamilegacy/minio:2025.7.23-debian-12-r5")
            .withEnv("MINIO_ROOT_USER", "export-test")
            .withEnv("MINIO_ROOT_PASSWORD", "export-test-local-only")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000));

    private static final List<Integer> EXITS = new CopyOnWriteArrayList<>();

    @Autowired
    private KafkaProperties kafkaProperties;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @TempDir
    Path temp;

    /** The database each alias names in this test. */
    private final Map<String, String> databases = new LinkedHashMap<>();
    private final List<Run> runs = new ArrayList<>();
    private String tenantTopic;
    private String migrationTopic;
    private String commandTopic;
    private String resultTopic;
    private Path exports;
    private Path readyFile;

    /** One watch, in a thread of its own; its context once the run has made it. */
    private record Run(Thread thread, AtomicReference<ConfigurableApplicationContext> context) {

        void close() throws InterruptedException {
            ConfigurableApplicationContext running = context.get();
            if (running != null) {
                running.close();
            }
            thread.join(Duration.ofSeconds(30));
        }
    }

    @BeforeEach
    void freshDatabaseAndTopics() throws Exception {
        databases.put(SHARED, TenancySql.freshDatabase("export_shared"));
        TenancySql.provision(databases.get(SHARED), "alpha", "beta");
        asSuperuser("SET ROLE tenant_owner",
                "CREATE TABLE t_alpha.tenant_probe (id uuid PRIMARY KEY, label text)",
                "CREATE TABLE t_beta.tenant_probe (id uuid PRIMARY KEY, label text)",
                "INSERT INTO t_alpha.tenant_probe VALUES ('" + ALPHA_ONE + "', 'alpha-one'), ('" + ALPHA_TWO
                        + "', 'alpha, \"two\"')",
                "INSERT INTO t_beta.tenant_probe VALUES ('" + BETA_ONE + "', 'beta-one')",
                "RESET ROLE",
                "CREATE TABLE ref.ref_probe (label text)",
                "INSERT INTO ref.ref_probe VALUES ('ref-row')",
                "CREATE TABLE platform.platform_probe (label text)",
                "INSERT INTO platform.platform_probe VALUES ('platform-row')");
        tenantTopic = "export-tenants-" + UUID.randomUUID() + ".v1";
        migrationTopic = "export-migrations-" + UUID.randomUUID() + ".v1";
        commandTopic = "export-commands-" + UUID.randomUUID() + ".v1";
        resultTopic = "export-results-" + UUID.randomUUID() + ".v1";
        ensureTopic(tenantTopic, true);
        ensureTopic(migrationTopic, false);
        ensureTopic(commandTopic, false);
        ensureTopic(resultTopic, false);
        sendTenant("alpha", CONTEXT);
        sendTenant("beta", CONTEXT);
        sendTenant("omega", "elsewhere");
        exports = Files.createDirectories(temp.resolve("exports"));
        readyFile = temp.resolve("migrate.ready");
        EXITS.clear();
    }

    @AfterEach
    void stopRuns() throws InterruptedException {
        for (Run run : runs) {
            run.close();
        }
    }

    @AfterAll
    static void stopMinio() {
        MINIO.stop();
    }

    // --- the topics and the database -------------------------------------------------------------

    /** A tenant record as the registry writes it, active, placed for {@code context} in {@code shared-1}. */
    private void sendTenant(String slug, String context) throws Exception {
        String json = """
                {"id": "%s", "name": "%s", "status": "active", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"%s": {"database": "%s", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": true, "graceDays": 90, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(slug, slug, context, SHARED, slug);
        kafkaTemplate.send(tenantTopic, slug, json).get(SEND_SECONDS, TimeUnit.SECONDS);
    }

    /** A command as the registry sends it, keyed by the slug; all on partition 0, in the order sent. */
    private void sendCommand(UUID commandId, String slug, String kind) throws Exception {
        String json = """
                {"commandId": "%s", "tenantId": "%s", "kind": "%s", "at": "2026-12-09T10:00:00Z"}
                """.formatted(commandId, slug, kind);
        kafkaTemplate.send(commandTopic, 0, slug, json).get(SEND_SECONDS, TimeUnit.SECONDS);
    }

    private List<ConsumerRecord<String, String>> results(int expected, Duration wait) {
        return consumeAll(resultTopic, expected, wait);
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private void asSuperuser(String... sql) throws SQLException {
        try (Connection connection = TenancySql.superuser(databases.get(SHARED));
                Statement statement = connection.createStatement()) {
            for (String each : sql) {
                statement.execute(each);
            }
        }
    }

    // --- the application -------------------------------------------------------------------------

    /** This test's topics and export directory, and {@code more}, over the service's settings. */
    private Map<String, String> settings(Map<String, String> more) {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("elioo.migrate.ready-file", readyFile.toString());
        args.put("elioo.tenancy.directory.source", "kafka");
        args.put("elioo.tenancy.directory.topic", tenantTopic);
        args.put("elioo.tenancy.migration-topic", migrationTopic);
        args.put("elioo.tenancy.command-topic", commandTopic);
        args.put("elioo.tenancy.command-result-topic", resultTopic);
        args.put("elioo.export.destination", "file:" + exports);
        args.putAll(more);
        return args;
    }

    private SpringApplication application(AtomicReference<ConfigurableApplicationContext> made) {
        return MigrateRun.application(EXITS::add, made::set);
    }

    /** {@code java -jar service.jar --elioo.migrate=deploy}: the tenant schemas get their changelog (and Liquibase's tables). */
    private void deploy() {
        AtomicReference<ConfigurableApplicationContext> made = new AtomicReference<>();
        String[] args = MigrateRun.arguments(databases, kafkaProperties.getBootstrapServers(), "deploy", settings(Map.of()));
        try (ConfigurableApplicationContext context = application(made).run(args)) {
            assertThat(context).isNotNull();
        }
        assertThat(EXITS).as("deploy").containsExactly(0);
        EXITS.clear();
    }

    /** {@code java -jar service.jar --elioo.export=<slug>}, closed when its runner exits. */
    private void export(String slug, Map<String, String> more) {
        AtomicReference<ConfigurableApplicationContext> made = new AtomicReference<>();
        String[] args = MigrateRun.exportArguments(databases, kafkaProperties.getBootstrapServers(), slug, settings(more));
        try (ConfigurableApplicationContext context = application(made).run(args)) {
            assertThat(context).isNotNull();
        }
    }

    /** {@code java -jar service.jar --elioo.migrate=watch}, in a thread of its own, until its ready file is there. */
    private void watch() {
        AtomicReference<ConfigurableApplicationContext> made = new AtomicReference<>();
        SpringApplication application = application(made);
        String[] args = MigrateRun.arguments(databases, kafkaProperties.getBootstrapServers(), "watch", settings(Map.of()));
        Thread thread = Thread.ofPlatform().name("export-watch-test").start(() -> application.run(args));
        runs.add(new Run(thread, made));
        await().atMost(START).until(() -> Files.exists(readyFile));
    }

    // --- the zip ---------------------------------------------------------------------------------

    private static Map<String, byte[]> entries(byte[] zip) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                entries.put(entry.getName(), in.readAllBytes());
            }
        }
        return entries;
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The one zip written under the export directory for {@code slug}. */
    private Path onlyZip(String slug) throws IOException {
        try (Stream<Path> files = Files.walk(exports.resolve(slug))) {
            List<Path> zips = files.filter(Files::isRegularFile).toList();
            assertThat(zips).as("files written for " + slug).hasSize(1);
            return zips.getFirst();
        }
    }

    /** The zip holds alpha's tables and only them, each listed in the manifest with its rows and sha256. */
    private static void assertAlphaZip(byte[] zip, UUID commandId) throws IOException {
        Map<String, byte[]> entries = entries(zip);
        // The full sample's slice adds its own tables to t_alpha, so the probes are required, not the only entries.
        assertThat(entries.keySet()).as("one CSV per table of t_alpha, Liquibase's excluded")
                .contains("manifest.json", "tenant_probe.csv", "migrate_probe.csv")
                .noneMatch(name -> name.startsWith("databasechangelog"));
        assertThat(text(entries.get("tenant_probe.csv")).lines().toList()).containsExactly(
                "id,label", ALPHA_ONE + ",alpha-one", ALPHA_TWO + ",\"alpha, \"\"two\"\"\"");
        assertThat(text(entries.get("migrate_probe.csv")).lines().toList()).containsExactly("id,label");
        entries.forEach((name, bytes) -> assertThat(text(bytes)).as(name)
                .doesNotContain("beta-one").doesNotContain("ref-row").doesNotContain("platform-row"));

        JsonNode manifest = JSON.readTree(entries.get("manifest.json"));
        assertThat(manifest.get("tenantId").asString()).isEqualTo("alpha");
        assertThat(manifest.get("service").asString()).isEqualTo(SERVICE);
        assertThat(manifest.get("context").asString()).isEqualTo(CONTEXT);
        assertThat(manifest.get("commandId").asString()).isEqualTo(commandId.toString());
        assertThat(manifest.get("createdAt").asString()).isNotBlank();
        Map<String, JsonNode> files = new LinkedHashMap<>();
        manifest.get("files").forEach(file -> files.put(file.get("name").asString(), file));
        assertThat(files.keySet()).as("the manifest lists every CSV and nothing else")
                .containsExactlyInAnyOrderElementsOf(entries.keySet().stream().filter(n -> !n.equals("manifest.json")).toList())
                .contains("tenant_probe.csv", "migrate_probe.csv");
        assertThat(files.get("tenant_probe.csv").get("rows").asLong()).isEqualTo(2);
        assertThat(files.get("migrate_probe.csv").get("rows").asLong()).isZero();
        files.forEach((name, file) -> assertThat(file.get("sha256").asString()).as(name)
                .isEqualTo(sha256(entries.get(name))));
    }

    private static String read(String path) {
        try (InputStream in = TenantExportIntegrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(path, e);
        }
    }

    // --- the tests -------------------------------------------------------------------------------

    @Test
    @DisplayName("--elioo.export=alpha writes alpha's zip, tables and manifest, nothing of beta, ref or platform, and exits 0")
    void exportRunModeWritesTheZipAndExits0() throws Exception {
        deploy();

        export("alpha", Map.of());

        assertThat(EXITS).containsExactly(0);
        Path zip = onlyZip("alpha");
        assertThat(zip.getFileName()).hasToString(ZIP);
        UUID commandId = UUID.fromString(zip.getParent().getFileName().toString());
        assertThat(commandId.version()).as("a fresh UUIDv7").isEqualTo(7);
        assertAlphaZip(Files.readAllBytes(zip), commandId);
        assertThat(exports.resolve("beta")).doesNotExist();
    }

    @Test
    @DisplayName("an export command for alpha is answered once: succeeded, valid against the schema, with the zip's"
            + " location, sha256 and size")
    void exportCommandIsAnsweredInWatch() throws Exception {
        watch();
        UUID commandId = UUID.randomUUID();

        sendCommand(commandId, "alpha", "export");

        List<ConsumerRecord<String, String>> answered = results(1, WAIT);
        assertThat(answered).hasSize(1);
        ConsumerRecord<String, String> result = answered.getFirst();
        assertThat(RESULT.validate(result.value(), InputFormat.JSON)).isEmpty();
        assertThat(result.key()).isEqualTo("alpha:" + SERVICE);
        assertThat(header(result, "tenant-id")).isEqualTo("alpha");
        Path zip = exports.resolve("alpha").resolve(commandId.toString()).resolve(ZIP);
        byte[] bytes = Files.readAllBytes(zip);
        JsonNode value = JSON.readTree(result.value());
        assertThat(value.get("commandId").asString()).isEqualTo(commandId.toString());
        assertThat(value.get("tenantId").asString()).isEqualTo("alpha");
        assertThat(value.get("kind").asString()).isEqualTo("export");
        assertThat(value.get("service").asString()).isEqualTo(SERVICE);
        assertThat(value.get("context").asString()).isEqualTo(CONTEXT);
        assertThat(value.get("status").asString()).isEqualTo("succeeded");
        assertThat(value.get("location").asString()).isEqualTo("file:" + zip);
        assertThat(value.get("sha256").asString()).isEqualTo(sha256(bytes));
        assertThat(value.get("bytes").asLong()).isEqualTo(bytes.length);
        assertThat(value.get("error").isNull()).isTrue();
        assertAlphaZip(bytes, commandId);
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(results(2, Duration.ofSeconds(1))).as("one result only").hasSize(1));
    }

    @Test
    @DisplayName("a remove-audit command is ignored: no result, nothing written")
    void removeAuditCommandIsIgnored() throws Exception {
        watch();
        UUID removeAudit = UUID.randomUUID();
        UUID export = UUID.randomUUID();

        sendCommand(removeAudit, "alpha", "remove-audit");
        // Behind it on the same partition: once its result is out, the remove-audit command has been taken.
        sendCommand(export, "alpha", "export");

        await().atMost(WAIT).until(() -> !results(1, Duration.ofSeconds(1)).isEmpty());
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(results(2, Duration.ofSeconds(1))).singleElement().satisfies(result ->
                        assertThat(result.value()).contains("\"commandId\":\"" + export + "\"")));
        assertThat(exports.resolve("alpha").resolve(removeAudit.toString())).doesNotExist();
    }

    @Test
    @DisplayName("an export command for a tenant not placed in this context, or not known, is ignored")
    void tenantNotPlacedHereIsIgnored() throws Exception {
        watch();
        UUID marker = UUID.randomUUID();

        sendCommand(UUID.randomUUID(), "omega", "export");
        sendCommand(UUID.randomUUID(), "zeta", "export");
        sendCommand(marker, "alpha", "export");

        await().atMost(WAIT).until(() -> !results(1, Duration.ofSeconds(1)).isEmpty());
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(results(2, Duration.ofSeconds(1))).singleElement().satisfies(result -> {
                    assertThat(result.key()).isEqualTo("alpha:" + SERVICE);
                    assertThat(result.value()).contains("\"commandId\":\"" + marker + "\"");
                }));
        assertThat(exports.resolve("omega")).doesNotExist();
        assertThat(exports.resolve("zeta")).doesNotExist();
    }

    @Test
    @DisplayName("the same command again never overwrites: its result is failed, by the exception's class, and the zip stays")
    void exportNeverOverwrites() throws Exception {
        watch();
        UUID commandId = UUID.randomUUID();

        sendCommand(commandId, "alpha", "export");
        sendCommand(commandId, "alpha", "export");

        List<ConsumerRecord<String, String>> answered = results(2, WAIT);
        assertThat(answered).hasSize(2);
        assertThat(answered).allSatisfy(result -> assertThat(RESULT.validate(result.value(), InputFormat.JSON)).isEmpty());
        JsonNode first = JSON.readTree(answered.get(0).value());
        JsonNode second = JSON.readTree(answered.get(1).value());
        assertThat(first.get("status").asString()).isEqualTo("succeeded");
        assertThat(second.get("status").asString()).isEqualTo("failed");
        assertThat(second.get("error").asString()).isEqualTo("IllegalStateException");
        assertThat(second.get("commandId").asString()).isEqualTo(commandId.toString());
        assertThat(second.get("location").isNull()).isTrue();
        assertThat(second.get("sha256").isNull()).isTrue();
        assertThat(second.get("bytes").isNull()).isTrue();
        Path zip = exports.resolve("alpha").resolve(commandId.toString()).resolve(ZIP);
        assertThat(sha256(Files.readAllBytes(zip))).as("the first zip").isEqualTo(first.get("sha256").asString());
        assertThat(onlyZip("alpha")).isEqualTo(zip);
    }

    @Test
    @DisplayName("an s3:// destination: the zip is uploaded under the prefix (MinIO)")
    void s3DestinationUploads() throws Exception {
        MINIO.start();
        String endpoint = "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000);
        try (S3Client s3 = S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("export-test", "export-test-local-only")))
                .forcePathStyle(true).build()) {
            String bucket = "tenant-exports-" + UUID.randomUUID().toString().substring(0, 8);
            s3.createBucket(request -> request.bucket(bucket));
            // The AWS default credentials chain reads these system properties first; the service never names a key.
            System.setProperty("aws.accessKeyId", "export-test");
            System.setProperty("aws.secretAccessKey", "export-test-local-only");
            try {
                export("alpha", Map.of("elioo.export.out", "s3://" + bucket + "/exports",
                        "elioo.export.s3-endpoint", endpoint, "elioo.export.s3-region", "us-east-1"));
            } finally {
                System.clearProperty("aws.accessKeyId");
                System.clearProperty("aws.secretAccessKey");
            }

            assertThat(EXITS).containsExactly(0);
            List<String> keys = s3.listObjectsV2Paginator(request -> request.bucket(bucket).prefix("exports/"))
                    .contents().stream().map(S3Object::key).toList();
            assertThat(keys).singleElement().asString().matches("exports/alpha/[0-9a-f-]{36}/" + ZIP.replace(".", "\\."));
            byte[] zip = s3.getObjectAsBytes(request -> request.bucket(bucket).key(keys.getFirst())).asByteArray();
            Map<String, byte[]> entries = entries(zip);
            assertThat(entries.keySet()).containsExactlyInAnyOrder("manifest.json", "tenant_probe.csv");
            assertThat(text(entries.get("tenant_probe.csv"))).contains("alpha-one").doesNotContain("beta-one");
            assertThat(exports.resolve("alpha")).as("nothing in the file destination").doesNotExist();
        }
    }
}
