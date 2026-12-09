package {{root}}.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;

import {{root}}.core.migrate.MigrateProperties;
import {{root}}.core.migrate.MigrateRunner;
import {{root}}.core.migrate.MigrationPlan;
import {{root}}.core.migrate.MigrationStep;
import {{root}}.core.migrate.MigrationSteps;
import {{root}}.core.tenancy.TenancyProperties;
import {{root}}.core.tenancy.TenantSchemaMigrator;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.TestTenancy;
import {{root}}.integration.messaging.AbstractMessagingIntegrationTest;
import {{root}}.integration.security.TestJwts;
import {{root}}.integration.security.TestPublicRoute;
import {{root}}.integration.security.TestSecurityConfig;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/**
 * Migrate watch on the reactive stack (P51, R8, R19, R22): {@code --elioo.migrate=watch} deploys as
 * {@code --elioo.migrate=deploy} does, touches {@code elioo.migrate.ready-file}, then stays up and migrates a tenant
 * whose record arrives on {@code platform.tenant.v1} as {@code provisioning}, or whose placement for this context moved.
 * Every schema's result, in deploy and in watch, goes out on {@code platform.tenant-migration.v1}. Each test runs the
 * real application ({@link SpringApplication}, the migrate run's lazy context, the Kafka directory source) against two
 * databases of its own and a tenant topic and a report topic of its own on the messaging test base's broker: the topic
 * starts with alpha ({@code shared-1}) and delta ({@code own-1}), both active. A watch runs in a thread of its own and
 * ends when the test closes its context. The servlet stack's test of the same name asks the same questions.
 */
@DisplayName("Migrate watch")
class MigrateWatchIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String CONTEXT = TenancySql.CONTEXT;
    private static final String SERVICE = TenancySql.SERVICE;
    private static final String SHARED = TenancySql.SHARED_ALIAS;
    private static final String OWN = TenancySql.OWN_ALIAS;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final Duration START = Duration.ofSeconds(90);
    private static final long SEND_SECONDS = 10;
    private static final Pattern TENANT_LINE = Pattern.compile("Migrated: tenant=([a-z0-9-]+), context=" + CONTEXT
            + ", database=([a-z0-9-]+), status=(succeeded|failed), changesets=(\\d+), ms=\\d+(, error=([A-Za-z0-9_$.]+))?");
    private static final Schema MIGRATION = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(read("/tenancy/platform.tenant-migration.v1.schema.json"));

    private static final List<Integer> EXITS = new CopyOnWriteArrayList<>();
    /** The tenant whose afterTenantSchema blocks on {@link #RELEASE}; null when none does. */
    private static final AtomicReference<String> BLOCKED = new AtomicReference<>();
    private static final AtomicReference<CountDownLatch> ENTERED = new AtomicReference<>();
    private static final AtomicReference<CountDownLatch> RELEASE = new AtomicReference<>();
    private static final AtomicBoolean RETURNED = new AtomicBoolean();
    /** Migrations of one schema in flight at once, by schema; and the most ever seen for any one schema. */
    private static final Map<String, AtomicInteger> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final AtomicInteger MOST_PER_SCHEMA = new AtomicInteger();

    @Autowired
    private KafkaProperties kafkaProperties;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @TempDir
    Path temp;

    private final Logger planLog = (Logger) LoggerFactory.getLogger("{{root}}.core.tenancy.TenantMigrationPlan");
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> logged = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            lines.add(event.getFormattedMessage());
        }
    };
    /** The database each alias names in this test. */
    private final Map<String, String> databases = new LinkedHashMap<>();
    private final List<Run> runs = new ArrayList<>();
    private String tenantTopic;
    private String migrationTopic;
    private Path readyFile;

    /** One application run, in a thread of its own; its context once the run has made it. */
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
    void freshDatabasesAndTopics() throws Exception {
        databases.put(SHARED, TenancySql.freshDatabase("watch_shared"));
        databases.put(OWN, TenancySql.freshDatabase("watch_own"));
        TenancySql.provision(databases.get(SHARED), "alpha");
        TenancySql.provision(databases.get(OWN), "delta");
        tenantTopic = "watch-tenants-" + UUID.randomUUID() + ".v1";
        migrationTopic = "watch-migrations-" + UUID.randomUUID() + ".v1";
        ensureTopic(tenantTopic, true);
        ensureTopic(migrationTopic, false);
        send(tenant("alpha", "active", SHARED, "2026-12-08T09:00:00Z"));
        send(tenant("delta", "active", OWN, "2026-12-08T09:00:00Z"));
        readyFile = temp.resolve("migrate.ready");
        EXITS.clear();
        BLOCKED.set(null);
        ENTERED.set(new CountDownLatch(1));
        RELEASE.set(new CountDownLatch(1));
        RETURNED.set(false);
        IN_FLIGHT.clear();
        MOST_PER_SCHEMA.set(0);
    }

    @AfterEach
    void stopRuns() throws InterruptedException {
        RELEASE.get().countDown();
        for (Run run : runs) {
            run.close();
        }
        planLog.detachAppender(logged);
    }

    // --- the topics and the database -------------------------------------------------------------

    /** A tenant record as the registry writes it, placed for this context on {@code alias}. */
    private record TenantValue(String slug, String json) {
    }

    private static TenantValue tenant(String slug, String status, String alias, String updatedAt) {
        return new TenantValue(slug, """
                {"id": "%s", "name": "%s", "status": "%s", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"%s": {"database": "%s", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "%s"}
                """.formatted(slug, slug, status, CONTEXT, alias, slug.replace('-', '_'), updatedAt));
    }

    private void send(TenantValue tenant) throws Exception {
        kafkaTemplate.send(tenantTopic, tenant.slug(), tenant.json()).get(SEND_SECONDS, TimeUnit.SECONDS);
    }

    /** One partition for records whose order matters to the test. */
    private void sendInOrder(TenantValue tenant) throws Exception {
        kafkaTemplate.send(tenantTopic, 0, tenant.slug(), tenant.json()).get(SEND_SECONDS, TimeUnit.SECONDS);
    }

    private List<ConsumerRecord<String, String>> reports(int expected, Duration wait) {
        return consumeAll(migrationTopic, expected, wait);
    }

    private static List<ConsumerRecord<String, String>> of(List<ConsumerRecord<String, String>> records, String slug) {
        return records.stream().filter(record -> (slug + ":" + SERVICE).equals(record.key())).toList();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private boolean exists(String alias, String qualified) throws SQLException {
        try (Connection connection = TenancySql.superuser(databases.get(alias));
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT to_regclass('" + qualified + "') IS NOT NULL")) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    private void asTenantOwner(String alias, String... sql) throws SQLException {
        try (Connection connection = TenancySql.superuser(databases.get(alias));
                Statement statement = connection.createStatement()) {
            statement.execute("SET ROLE tenant_owner");
            for (String each : sql) {
                statement.execute(each);
            }
        }
    }

    // --- the application -------------------------------------------------------------------------

    private List<String> arguments(String mode, Map<String, String> more) {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("spring.r2dbc.url", TenancySql.r2dbcUrl(databases.get(SHARED)));
        args.put("spring.r2dbc.username", TenancySql.APP_LOGIN);
        args.put("spring.r2dbc.password", TenancySql.APP_PASSWORD);
        args.put("spring.liquibase.url", TenancySql.jdbcUrl(databases.get(SHARED)));
        args.put("spring.liquibase.user", TenancySql.APP_LOGIN);
        args.put("spring.liquibase.password", TenancySql.APP_PASSWORD);
        args.put("elioo.migrate.username", TenancySql.MIGRATOR_LOGIN);
        args.put("elioo.migrate.password", TenancySql.MIGRATOR_PASSWORD);
        args.put("elioo.migrate.ready-file", readyFile.toString());
        args.put("elioo.tenancy.platform-database", SHARED);
        args.put("elioo.tenancy.directory.source", "kafka");
        args.put("elioo.tenancy.directory.topic", tenantTopic);
        args.put("elioo.tenancy.migration-topic", migrationTopic);
        args.put("spring.kafka.bootstrap-servers", String.join(",", kafkaProperties.getBootstrapServers()));
        databases.forEach((alias, database) -> {
            String prefix = "elioo.tenancy.databases." + alias + ".";
            args.put(prefix + "jdbc-url", TenancySql.jdbcUrl(database));
            args.put(prefix + "r2dbc-url", TenancySql.r2dbcUrl(database));
            args.put(prefix + "username", TenancySql.APP_LOGIN);
            args.put(prefix + "password", TenancySql.APP_PASSWORD);
            args.put(prefix + "max-pool-size", "2");
        });
        args.put("spring.security.oauth2.resourceserver.jwt.audiences", TestJwts.AUDIENCE);
        args.put("elioo.security.roles", String.join(",", AbstractIntegrationTest.serviceRoles()) + ","
                + String.join(",", AbstractIntegrationTest.KIT_TEST_ROLES));
        args.put("spring.profiles.active", "test,integration");
        args.put("management.tracing.export.otlp.enabled", "false");
        args.put("management.otlp.metrics.export.enabled", "false");
        TestTenancy.properties(new DynamicPropertyRegistry() {
            @Override
            public void add(String name, Supplier<Object> valueSupplier) {
                args.putIfAbsent(name, String.valueOf(valueSupplier.get()));
            }
        });
        args.putAll(more);
        args.put("elioo.migrate", mode);
        return args.entrySet().stream().map(entry -> "--" + entry.getKey() + "=" + entry.getValue()).toList();
    }

    /** Keeps the tests' own configurations (this package, every other integration test's) out of the scan. */
    private static final class IntegrationTestsOut extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
            return reader.getClassMetadata().getClassName().startsWith("{{root}}.integration.");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IntegrationTestsOut;
        }

        @Override
        public int hashCode() {
            return IntegrationTestsOut.class.hashCode();
        }
    }

    // The run's own bean classes below carry no @Configuration (their @Bean methods work as they are): this class is a
    // Spring test, which would take a nested @Configuration class for its own context.

    /** The exit goes to {@link #EXITS}; the service's own runner would end the JVM. */
    static class RecordedExit {
        @Bean
        MigrateRunner migrateRunner(MigrateProperties properties, MigrationPlan plan,
                ConfigurableApplicationContext context) {
            return new MigrateRunner(properties, plan, context, EXITS::add);
        }
    }

    /** The kit's test tenant changelog instead of the service's (which has no changeset in the kit alone). */
    static class TestChangelog {
        @Bean
        @Primary
        TenantSchemaMigrator testTenantSchemaMigrator(TenancyProperties tenancy, MigrateProperties migrate,
                MigrationSteps steps, Clock clock) {
            return new TenantSchemaMigrator(tenancy, migrate, TenancySql.SERVICE, clock, steps,
                    TenancySql.TEST_TENANT_CHANGELOG);
        }
    }

    /**
     * After each tenant schema: counts the migrations of that schema in flight, each holding its place for a while, and
     * for {@link #BLOCKED}'s tenant waits for {@link #RELEASE}, then marks {@link #RETURNED}.
     */
    static class RecordingStep {
        @Bean
        MigrationStep recording() {
            return new MigrationStep() {
                @Override
                public void afterDatabase(Connection migrator, String alias) {
                }

                @Override
                public void afterTenantSchema(Connection migrator, String tenantId, String schema) {
                    AtomicInteger inFlight = IN_FLIGHT.computeIfAbsent(schema, key -> new AtomicInteger());
                    MOST_PER_SCHEMA.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(200);
                        if (tenantId.equals(BLOCKED.get())) {
                            ENTERED.get().countDown();
                            RELEASE.get().await(60, TimeUnit.SECONDS);
                            RETURNED.set(true);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                }
            };
        }
    }

    private SpringApplication application(AtomicReference<ConfigurableApplicationContext> made) {
        SpringApplication application = new SpringApplication(RecordedExit.class, TestChangelog.class,
                RecordingStep.class, TestSecurityConfig.class, TestPublicRoute.class, {{root}}.{{Application}}.class);
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("integrationTestsOut",
                new IntegrationTestsOut()));
        // Boot resets Logback as each run starts, which stops and drops an appender added before it: attach once it is set
        // up.
        application.addInitializers(context -> {
            made.set(context);
            logged.start();
            planLog.addAppender(logged);
        });
        return application;
    }

    /** {@code java -jar service.jar --elioo.migrate=watch}, in a thread of its own: it returns once the run started. */
    private void watch(Map<String, String> more) {
        AtomicReference<ConfigurableApplicationContext> made = new AtomicReference<>();
        SpringApplication application = application(made);
        String[] args = arguments("watch", more).toArray(String[]::new);
        Thread thread = Thread.ofPlatform().name("migrate-watch-test").start(() -> application.run(args));
        runs.add(new Run(thread, made));
    }

    private void watch() {
        watch(Map.of());
    }

    /** {@code java -jar service.jar --elioo.migrate=deploy}, closed when its runner exits. */
    private void deploy() {
        AtomicReference<ConfigurableApplicationContext> made = new AtomicReference<>();
        try (ConfigurableApplicationContext context = application(made).run(arguments("deploy", Map.of())
                .toArray(String[]::new))) {
            assertThat(context).isNotNull();
        }
    }

    private void awaitReady() {
        await().atMost(START).until(() -> Files.exists(readyFile));
    }

    private void stopWatches() throws InterruptedException {
        for (Run run : runs) {
            run.close();
        }
        runs.clear();
    }

    /** The tenant lines, in order: {@code [tenant, database, status, changesets, error]}. */
    private List<List<String>> tenantLines() {
        List<List<String>> found = new ArrayList<>();
        for (String line : lines) {
            Matcher matcher = TENANT_LINE.matcher(line);
            if (matcher.matches()) {
                found.add(Arrays.asList(matcher.group(1), matcher.group(2), matcher.group(3), matcher.group(4),
                        matcher.group(6)));
            }
        }
        return found;
    }

    private List<List<String>> tenantLines(String slug) {
        return tenantLines().stream().filter(line -> line.getFirst().equals(slug)).toList();
    }

    private static String read(String path) {
        try (InputStream in = MigrateWatchIntegrationTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(path, e);
        }
    }

    // --- the tests -------------------------------------------------------------------------------

    @Test
    @DisplayName("a new tenant whose record arrives as provisioning is migrated and reported succeeded, valid against the schema")
    void newProvisioningTenantIsMigratedAndReported() throws Exception {
        watch();
        awaitReady();
        TenancySql.provision(databases.get(SHARED), "epsilon");

        send(tenant("epsilon", "provisioning", SHARED, "2026-12-09T09:00:00Z"));

        await().atMost(WAIT).until(() -> exists(SHARED, "t_epsilon.migrate_probe"));
        List<ConsumerRecord<String, String>> epsilon = of(reports(3, WAIT), "epsilon");
        assertThat(epsilon).hasSize(1);
        assertThat(MIGRATION.validate(epsilon.getFirst().value(), InputFormat.JSON)).isEmpty();
        assertThat(epsilon.getFirst().value()).contains("\"status\":\"succeeded\"").contains("\"tenantId\":\"epsilon\"");
        assertThat(header(epsilon.getFirst(), "tenant-id")).isEqualTo("epsilon");
        assertThat(EXITS).isEmpty();
    }

    @Test
    @DisplayName("a schema whose changelog lock is held is reported failed, by the lock exception's class")
    void migrateReportsAndSuspendsAStuckSchema() throws Exception {
        watch(Map.of("elioo.migrate.lock-wait", "1s"));
        awaitReady();
        TenancySql.provision(databases.get(SHARED), "epsilon");
        asTenantOwner(SHARED,
                "CREATE TABLE t_epsilon.databasechangeloglock (id int PRIMARY KEY, locked boolean NOT NULL,"
                        + " lockgranted timestamp, lockedby varchar(255))",
                "INSERT INTO t_epsilon.databasechangeloglock VALUES (1, true, now(), 'another migrator')");

        send(tenant("epsilon", "provisioning", SHARED, "2026-12-09T09:00:00Z"));

        await().atMost(Duration.ofMinutes(3)).until(() -> !of(reports(3, Duration.ofSeconds(1)), "epsilon").isEmpty());
        ConsumerRecord<String, String> failed = of(reports(3, WAIT), "epsilon").getFirst();
        assertThat(MIGRATION.validate(failed.value(), InputFormat.JSON)).isEmpty();
        assertThat(failed.value()).contains("\"status\":\"failed\"");
        List<String> line = tenantLines("epsilon").getFirst();
        assertThat(line.get(2)).isEqualTo("failed");
        assertThat(line.get(4)).as("Liquibase's lock exception, by its class").isEqualTo("LockException");
        assertThat(failed.value()).contains("\"error\":\"" + line.get(4) + "\"");
        assertThat(exists(SHARED, "t_epsilon.migrate_probe")).isFalse();
    }

    @Test
    @DisplayName("an active record of a tenant whose placement did not move changes nothing, and nothing is reported")
    void activeTenantIsNotRemigrated() throws Exception {
        watch();
        awaitReady();
        TenancySql.provision(databases.get(SHARED), "epsilon");

        sendInOrder(tenant("alpha", "active", SHARED, "2026-12-09T09:00:00Z"));
        // A tenant that is migrated, behind alpha's record on the same partition: once its report is out, alpha's record
        // has been taken.
        sendInOrder(tenant("epsilon", "provisioning", SHARED, "2026-12-09T09:00:00Z"));

        await().atMost(WAIT).until(() -> !of(reports(3, Duration.ofSeconds(1)), "epsilon").isEmpty());
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(tenantLines("alpha")).as("deploy's line only").hasSize(1));
        assertThat(of(reports(4, Duration.ofSeconds(3)), "alpha")).as("deploy's report only").hasSize(1);
    }

    @Test
    @DisplayName("a tenant whose placement moves to own-1 is migrated in own-1's database")
    void movedPlacementIsMigrated() throws Exception {
        TenancySql.provision(databases.get(OWN), "alpha");
        watch();
        awaitReady();
        assertThat(exists(OWN, "t_alpha.migrate_probe")).isFalse();

        send(tenant("alpha", "active", OWN, "2026-12-09T09:00:00Z"));

        await().atMost(WAIT).until(() -> exists(OWN, "t_alpha.migrate_probe"));
        await().atMost(WAIT).untilAsserted(() -> assertThat(tenantLines("alpha")).hasSize(2));
        assertThat(tenantLines("alpha").getLast().subList(1, 3)).containsExactly(OWN, "succeeded");
        assertThat(of(reports(4, WAIT), "alpha")).hasSize(2);
    }

    @Test
    @DisplayName("watch restarted over the same topic reports each provisioning tenant succeeded with no changeset, and no"
            + " schema is ever migrated twice at once")
    void watchReplayIsIdempotent() throws Exception {
        TenancySql.provision(databases.get(SHARED), "epsilon");
        TenantValue epsilon = tenant("epsilon", "provisioning", SHARED, "2026-12-09T09:00:00Z");
        send(epsilon);
        watch();
        awaitReady();
        assertThat(tenantLines("epsilon")).hasSize(1);
        stopWatches();
        await().atMost(WAIT).until(() -> !Files.exists(readyFile));
        lines.clear();

        watch();
        awaitReady();
        // The topic replayed while watching: the same record twice more.
        sendInOrder(epsilon);
        sendInOrder(epsilon);

        await().atMost(WAIT).untilAsserted(() -> assertThat(tenantLines("epsilon")).hasSizeGreaterThanOrEqualTo(2));
        await().during(Duration.ofSeconds(2)).atMost(WAIT).untilAsserted(() ->
                assertThat(of(reports(4, Duration.ofSeconds(1)), "epsilon")).hasSize(1 + tenantLines("epsilon").size()));
        assertThat(tenantLines("epsilon")).allSatisfy(line -> {
            assertThat(line.get(2)).isEqualTo("succeeded");
            assertThat(line.get(3)).as("changesets").isEqualTo("0");
        });
        List<ConsumerRecord<String, String>> reported = of(reports(4, WAIT), "epsilon");
        assertThat(reported).allSatisfy(record -> assertThat(record.value()).contains("\"status\":\"succeeded\""));
        assertThat(MOST_PER_SCHEMA.get()).as("migrations of one schema at once").isEqualTo(1);
    }

    @Test
    @DisplayName("deploy reports every tenant schema once, each valid against the schema, keyed <slug>:<service>")
    void deployReportsEverySchema() throws Exception {
        TenancySql.provision(databases.get(SHARED), "epsilon");
        send(tenant("epsilon", "provisioning", SHARED, "2026-12-09T09:00:00Z"));

        deploy();

        assertThat(EXITS).containsExactly(0);
        List<ConsumerRecord<String, String>> reported = reports(3, WAIT);
        assertThat(reported).extracting(ConsumerRecord::key).containsExactlyInAnyOrder(
                "alpha:" + SERVICE, "delta:" + SERVICE, "epsilon:" + SERVICE);
        assertThat(reported).allSatisfy(record -> {
            assertThat(MIGRATION.validate(record.value(), InputFormat.JSON)).isEmpty();
            assertThat(record.value()).contains("\"status\":\"succeeded\"");
            assertThat(record.key()).startsWith(header(record, "tenant-id") + ":");
        });
    }

    @Test
    @DisplayName("a schema's steps have returned before its result is reported")
    void stepRunsBeforeTheReport() throws Exception {
        BLOCKED.set("epsilon");
        watch();
        awaitReady();
        TenancySql.provision(databases.get(SHARED), "epsilon");

        send(tenant("epsilon", "provisioning", SHARED, "2026-12-09T09:00:00Z"));

        assertThat(ENTERED.get().await(WAIT.toSeconds(), TimeUnit.SECONDS)).as("the step started").isTrue();
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(of(reports(3, Duration.ofSeconds(1)), "epsilon")).isEmpty());
        assertThat(RETURNED.get()).isFalse();
        RELEASE.get().countDown();
        await().atMost(WAIT).until(() -> !of(reports(3, Duration.ofSeconds(1)), "epsilon").isEmpty());
        assertThat(RETURNED.get()).as("the step returned before the record was produced").isTrue();
    }

    @Test
    @DisplayName("the ready file is absent while the deploy phase runs, a stale one included, and present after it")
    void readyFileAfterDeployPhase() throws Exception {
        Files.createFile(readyFile);
        BLOCKED.set("alpha");

        watch();

        assertThat(ENTERED.get().await(START.toSeconds(), TimeUnit.SECONDS)).as("the deploy phase reached alpha").isTrue();
        assertThat(readyFile).doesNotExist();
        RELEASE.get().countDown();
        awaitReady();
        assertThat(tenantLines()).extracting(List::getFirst).containsExactlyInAnyOrder("alpha", "delta");
    }
}
