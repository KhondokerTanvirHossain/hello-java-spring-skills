package {{root}}.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.test.context.DynamicPropertyRegistry;

import {{root}}.core.migrate.MigrateProperties;
import {{root}}.core.migrate.MigrateRunner;
import {{root}}.core.migrate.MigrationPlan;
import {{root}}.core.migrate.MigrationStep;
import {{root}}.core.migrate.MigrationSteps;
import {{root}}.core.tenancy.TenancyProperties;
import {{root}}.core.tenancy.TenantDirectory;
import {{root}}.core.tenancy.TenantSchemaMigrator;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.TestTenancy;
import {{root}}.integration.messaging.AbstractMessagingIntegrationTest;
import {{root}}.integration.security.TestJwts;
import {{root}}.integration.security.TestPublicRoute;
import {{root}}.integration.security.TestSecurityConfig;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Migrate deploy across tenant schemas on the reactive stack (P51, R7, R19): {@code --elioo.migrate=deploy} with tenancy
 * waits for the tenant directory, applies {@code ref/} and {@code platform/} once per database, then the tenant changelog
 * to every tenant schema the directory places in this context, as the migrator, and exits 0, or 1 when anything failed.
 * Each test runs the real application ({@link SpringApplication}, the migrate run's lazy context included) against two
 * databases of its own on the shared Postgres: {@code shared-1} holds alpha, beta, north-clinic, gamma (suspended) and
 * omega (provisioning), {@code own-1} holds delta, as {@code tenancy/test-tenants.json} places them. A run that exits 0
 * proves the directory's source was started in the migrate run, and that every schema's result was reported on
 * {@code platform.tenant-migration.v1}, on the messaging test base's broker. The tenant changelog is the kit's test one
 * ({@link TenancySql#TEST_TENANT_CHANGELOG}: the service's, then {@code migrate_probe}). The exit is recorded, never
 * {@code System.exit}. The servlet stack's test of the same name asks the same questions.
 */
@DisplayName("Migrate deploy across tenant schemas")
class MigrateTenantsIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String CONTEXT = TenancySql.CONTEXT;
    private static final String SHARED = TenancySql.SHARED_ALIAS;
    private static final String OWN = TenancySql.OWN_ALIAS;
    /** Every tenant the test directory places in this context, by database; none is removed. */
    private static final Map<String, List<String>> PLACED = Map.of(
            SHARED, List.of("alpha", "beta", "north-clinic", "gamma", "omega"),
            OWN, List.of("delta"));
    /** Where every run reports each schema's result (tenancy.properties). */
    private static final String REPORTS = "platform.tenant-migration.v1";
    private static final Pattern TENANT_LINE = Pattern.compile("Migrated: tenant=([a-z0-9-]+), context=" + CONTEXT
            + ", database=([a-z0-9-]+), status=(succeeded|failed), changesets=(\\d+), ms=\\d+(, error=([A-Za-z0-9_$]+))?");

    private static final List<Integer> EXITS = new CopyOnWriteArrayList<>();
    private static final List<String> STEPS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger RUNNING = new AtomicInteger();
    private static final AtomicInteger MOST_AT_ONCE = new AtomicInteger();

    @Autowired
    private KafkaProperties kafkaProperties;

    private final Logger planLog = (Logger) LoggerFactory.getLogger("{{root}}.core.tenancy.TenantMigrationPlan");
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    /** The database each alias names in this test. */
    private final Map<String, String> databases = new LinkedHashMap<>();

    @BeforeEach
    void freshDatabases() throws SQLException {
        databases.put(SHARED, TenancySql.freshDatabase("migrate_shared"));
        databases.put(OWN, TenancySql.freshDatabase("migrate_own"));
        TenancySql.provision(databases.get(SHARED), PLACED.get(SHARED).toArray(String[]::new));
        TenancySql.provision(databases.get(OWN), PLACED.get(OWN).toArray(String[]::new));
        ensureTopic(REPORTS, false);
        EXITS.clear();
        STEPS.clear();
        RUNNING.set(0);
        MOST_AT_ONCE.set(0);
    }

    @AfterEach
    void detach() {
        planLog.detachAppender(logged);
    }

    // --- the database ----------------------------------------------------------------------------

    private List<String> strings(String alias, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection connection = TenancySql.superuser(databases.get(alias));
                Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    private boolean exists(String alias, String qualified) throws SQLException {
        return strings(alias, "SELECT (to_regclass('" + qualified + "') IS NOT NULL)::text").getFirst().equals("true");
    }

    private void asTenantOwner(String alias, String sql) throws SQLException {
        try (Connection connection = TenancySql.superuser(databases.get(alias));
                Statement statement = connection.createStatement()) {
            statement.execute("SET ROLE tenant_owner");
            statement.execute(sql);
        }
    }

    // --- the application -------------------------------------------------------------------------

    private static String r2dbcUrl(String database) {
        return "r2dbc:postgresql://" + AbstractIntegrationTest.POSTGRES.getHost() + ":"
                + AbstractIntegrationTest.POSTGRES.getMappedPort(5432) + "/" + database;
    }

    /** The service's own settings for a run against {@link #databases}, as command-line arguments; {@code more} wins. */
    private List<String> arguments(Map<String, String> more) {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("spring.r2dbc.url", r2dbcUrl(databases.get(SHARED)));
        args.put("spring.r2dbc.username", TenancySql.APP_LOGIN);
        args.put("spring.r2dbc.password", TenancySql.APP_PASSWORD);
        args.put("spring.liquibase.url", TenancySql.jdbcUrl(databases.get(SHARED)));
        args.put("spring.liquibase.user", TenancySql.APP_LOGIN);
        args.put("spring.liquibase.password", TenancySql.APP_PASSWORD);
        args.put("elioo.migrate.username", TenancySql.MIGRATOR_LOGIN);
        args.put("elioo.migrate.password", TenancySql.MIGRATOR_PASSWORD);
        args.put("elioo.tenancy.platform-database", SHARED);
        args.put("spring.kafka.bootstrap-servers", String.join(",", kafkaProperties.getBootstrapServers()));
        databases.forEach((alias, database) -> {
            String prefix = "elioo.tenancy.databases." + alias + ".";
            args.put(prefix + "jdbc-url", TenancySql.jdbcUrl(database));
            args.put(prefix + "r2dbc-url", r2dbcUrl(database));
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
        // The tenancy layer points the tenant directory at tenancy/test-tenants.json; this run's own databases and
        // logins, set above, win over the shared ones it registers for every other test.
        TestTenancy.properties(new DynamicPropertyRegistry() {
            @Override
            public void add(String name, Supplier<Object> valueSupplier) {
                args.putIfAbsent(name, String.valueOf(valueSupplier.get()));
            }
        });
        args.putAll(more);
        args.put("elioo.migrate", "deploy");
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

    /** Records what each step saw: the login, and whether the tables of its database or schema were there. */
    static class RecordingSteps {
        @Bean
        MigrationStep recording() {
            return new MigrationStep() {
                @Override
                public void afterDatabase(Connection migrator, String alias) throws SQLException {
                    STEPS.add("database:" + alias + ":" + seen(migrator, "platform.outbox_event"));
                }

                @Override
                public void afterTenantSchema(Connection migrator, String tenantId, String schema) throws SQLException {
                    STEPS.add("schema:" + tenantId + ":" + schema + ":" + seen(migrator, schema + ".migrate_probe"));
                }
            };
        }

        private static String seen(Connection migrator, String table) throws SQLException {
            try (Statement statement = migrator.createStatement(); ResultSet rs = statement.executeQuery(
                    "SELECT current_user, to_regclass('" + table + "') IS NOT NULL")) {
                rs.next();
                return rs.getString(1) + ":table=" + rs.getBoolean(2);
            }
        }
    }

    /** Counts the schemas being migrated at once: each holds its place for a while. */
    static class CountingSteps {
        @Bean
        MigrationStep counting() {
            return new MigrationStep() {
                @Override
                public void afterDatabase(Connection migrator, String alias) {
                }

                @Override
                public void afterTenantSchema(Connection migrator, String tenantId, String schema) {
                    MOST_AT_ONCE.accumulateAndGet(RUNNING.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        RUNNING.decrementAndGet();
                    }
                }
            };
        }
    }

    static class FailingForBeta {
        @Bean
        MigrationStep failingForBeta() {
            return new MigrationStep() {
                @Override
                public void afterDatabase(Connection migrator, String alias) {
                }

                @Override
                public void afterTenantSchema(Connection migrator, String tenantId, String schema) throws SQLException {
                    if ("beta".equals(tenantId)) {
                        throw new SQLException("a step that cannot finish, with a value in its message: 4711");
                    }
                }
            };
        }
    }

    /** omega's newer record says removed: the file's provisioning record is older and loses. */
    static class OmegaRemoved {
        @Bean
        @Lazy(false)
        Object omegaRemoved(TenantDirectory directory) {
            directory.apply("omega", """
                    {"id": "omega", "modes": ["realm"], "status": "removed",
                     "placements": {"%s": {"database": "shared-1", "schema": "t_omega"}},
                     "updatedAt": "2026-12-09T09:00:00Z"}""".formatted(CONTEXT));
            return "omega removed";
        }
    }

    /** The service, run as {@code java -jar service.jar --elioo.migrate=deploy}, closed when its runner exits. */
    private void deploy(Map<String, String> more, Class<?>... configurations) {
        List<Class<?>> sources = new ArrayList<>(List.of(RecordedExit.class, TestChangelog.class));
        sources.addAll(List.of(configurations));
        sources.addAll(List.of(TestSecurityConfig.class, TestPublicRoute.class, {{root}}.{{Application}}.class));
        SpringApplication application = new SpringApplication(sources.toArray(Class<?>[]::new));
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("integrationTestsOut",
                new IntegrationTestsOut()));
        // Boot resets Logback as the run starts, which stops and drops an appender added before it: attach once it is set up.
        application.addInitializers(context -> {
            logged.start();
            planLog.addAppender(logged);
        });
        try (ConfigurableApplicationContext context = application.run(arguments(more).toArray(String[]::new))) {
            assertThat(context).isNotNull();
        }
    }

    private void deploy(Class<?>... configurations) {
        deploy(Map.of(), configurations);
    }

    private List<String> planLines() {
        return logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** The tenant lines, by tenant: {@code [database, status, changesets, error]}. */
    private Map<String, List<String>> tenantLines() {
        Map<String, List<String>> lines = new LinkedHashMap<>();
        for (String line : planLines()) {
            Matcher matcher = TENANT_LINE.matcher(line);
            if (matcher.matches()) {
                assertThat(lines.put(matcher.group(1), Arrays.asList(matcher.group(2), matcher.group(3),
                        matcher.group(4), matcher.group(6)))).as("one line per schema").isNull();
            }
        }
        return lines;
    }

    private static List<String> allTenants() {
        return PLACED.values().stream().flatMap(List::stream).toList();
    }

    // --- the tests -------------------------------------------------------------------------------

    @Test
    @DisplayName("deploy migrates every placed tenant schema in its own database, after ref/ and platform/ in each, and exits 0")
    void deployMigratesEverySchemaInItsDatabase() throws SQLException {
        deploy();

        assertThat(EXITS).containsExactly(0);
        for (Map.Entry<String, List<String>> placed : PLACED.entrySet()) {
            String other = placed.getKey().equals(SHARED) ? OWN : SHARED;
            for (String slug : placed.getValue()) {
                String schema = "t_" + slug.replace('-', '_');
                assertThat(exists(placed.getKey(), schema + ".migrate_probe")).as(slug).isTrue();
                assertThat(exists(other, schema + ".migrate_probe")).as(slug + " in " + other).isFalse();
            }
            assertThat(exists(placed.getKey(), "platform.outbox_event")).isTrue();
            assertThat(exists(placed.getKey(), "platform.idempotency_key")).isTrue();
        }
    }

    @Test
    @DisplayName("deploy logs one line per database, one per tenant schema, then the summary")
    void deployLogsOneLinePerSchemaAndASummary() {
        deploy();

        assertThat(EXITS).containsExactly(0);
        List<String> lines = planLines();
        Map<String, List<String>> tenants = tenantLines();
        assertThat(tenants.keySet()).containsExactlyInAnyOrderElementsOf(allTenants());
        PLACED.forEach((alias, slugs) -> slugs.forEach(slug -> {
            assertThat(tenants.get(slug).subList(0, 2)).as(slug).containsExactly(alias, "succeeded");
            assertThat(Integer.parseInt(tenants.get(slug).get(2))).as(slug + " changesets").isPositive();
            assertThat(tenants.get(slug).get(3)).as(slug + " error").isNull();
        }));
        assertThat(lines).filteredOn(line -> line.startsWith("Migrated: database="))
                .hasSize(2)
                .allMatch(line -> line.matches("Migrated: database=(shared-1|own-1), status=succeeded, changesets=[1-9]\\d*,"
                        + " ms=\\d+"));
        assertThat(lines).hasSize(2 + allTenants().size() + 1);
        assertThat(lines.getLast()).matches("Migrate deploy: schemas=6, succeeded=6, failed=0, ms=\\d+");
    }

    @Test
    @DisplayName("every table in a tenant schema, Liquibase's included, is owned by tenant_owner")
    void tablesAreOwnedByTenantOwner() throws SQLException {
        deploy();

        assertThat(EXITS).containsExactly(0);
        for (Map.Entry<String, List<String>> placed : PLACED.entrySet()) {
            List<String> owners = strings(placed.getKey(), "SELECT schemaname || '.' || tablename || ':' || tableowner"
                    + " FROM pg_tables WHERE schemaname LIKE 't\\_%' ORDER BY 1");
            List<String> expected = new ArrayList<>();
            for (String slug : placed.getValue().stream().sorted().toList()) {
                String schema = "t_" + slug.replace('-', '_');
                for (String table : List.of("databasechangelog", "databasechangeloglock", "migrate_probe")) {
                    expected.add(schema + "." + table + ":tenant_owner");
                }
            }
            // Every table the schemas hold, the service's tenant tables among them, is the owner's.
            assertThat(owners).as(placed.getKey()).containsAll(expected)
                    .allSatisfy(owner -> assertThat(owner).endsWith(":tenant_owner"));
        }
    }

    @Test
    @DisplayName("a tenant role cannot read Liquibase's tables in its own schema (42501), yet reads its tables")
    void tenantRoleCannotTouchChangelogTables() throws SQLException {
        deploy();

        assertThat(EXITS).containsExactly(0);
        try (Connection app = TenancySql.connect(databases.get(SHARED), TenancySql.APP_LOGIN, TenancySql.APP_PASSWORD);
                Statement statement = app.createStatement()) {
            for (String suffix : List.of("_rw", "_ro")) {
                statement.execute("SET ROLE t_alpha__" + CONTEXT + suffix);
                for (String table : List.of("databasechangelog", "databasechangeloglock")) {
                    Throwable refused = catchThrowable(
                            () -> statement.executeQuery("SELECT count(*) FROM t_alpha." + table).close());
                    assertThat(refused).as(suffix + " " + table).isInstanceOf(SQLException.class);
                    assertThat(((SQLException) refused).getSQLState()).as(suffix + " " + table).isEqualTo("42501");
                }
                try (ResultSet rs = statement.executeQuery("SELECT count(*) FROM t_alpha.migrate_probe")) {
                    assertThat(rs.next()).isTrue();
                }
                statement.execute("RESET ROLE");
            }
        }
    }

    @Test
    @DisplayName("with parallelism 2, two schemas migrate at once and never more")
    void parallelismIsRespected() {
        deploy(Map.of("elioo.migrate.parallelism", "2"), CountingSteps.class);

        assertThat(EXITS).containsExactly(0);
        assertThat(MOST_AT_ONCE.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("one schema that fails fails the run (exit 1), and every other schema still migrates")
    void oneFailedSchemaFailsTheRunButNotTheOthers() throws SQLException {
        asTenantOwner(SHARED, "CREATE TABLE t_beta.migrate_probe (already_here int)");

        deploy();

        assertThat(EXITS).containsExactly(1);
        Map<String, List<String>> tenants = tenantLines();
        assertThat(tenants.get("beta").subList(0, 2)).containsExactly(SHARED, "failed");
        assertThat(tenants.get("beta").get(3)).as("the error's class").isNotBlank();
        assertThat(planLines()).noneMatch(line -> line.contains("already exists") || line.contains("already_here"));
        allTenants().stream().filter(slug -> !slug.equals("beta")).forEach(slug ->
                assertThat(tenants.get(slug).get(1)).as(slug).isEqualTo("succeeded"));
        assertThat(planLines().getLast()).matches("Migrate deploy: schemas=6, succeeded=5, failed=1, ms=\\d+");
    }

    @Test
    @DisplayName("a database whose platform/ fails fails the run; its tenants are not attempted and fail with its error")
    void failedDatabaseFailsItsTenantsOnly() throws SQLException {
        try (Connection connection = TenancySql.superuser(databases.get(OWN));
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE platform.outbox_event (already_here int)");
        }

        deploy();

        assertThat(EXITS).containsExactly(1);
        Pattern failedDatabase = Pattern.compile(
                "Migrated: database=" + OWN + ", status=failed, changesets=0, ms=\\d+, error=([A-Za-z0-9_$]+)");
        String error = planLines().stream().map(failedDatabase::matcher).filter(Matcher::matches)
                .map(matcher -> matcher.group(1)).findFirst().orElseThrow();
        Map<String, List<String>> tenants = tenantLines();
        assertThat(tenants.get("delta")).containsExactly(OWN, "failed", "0", error);
        assertThat(exists(OWN, "t_delta.migrate_probe")).isFalse();
        PLACED.get(SHARED).forEach(slug -> assertThat(tenants.get(slug).get(1)).as(slug).isEqualTo("succeeded"));
        assertThat(planLines()).noneMatch(line -> line.contains("already exists") || line.contains("already_here"));
        assertThat(planLines().getLast()).matches("Migrate deploy: schemas=6, succeeded=5, failed=1, ms=\\d+");
    }

    @Test
    @DisplayName("a directory that does not catch up within elioo.migrate.directory-timeout fails the run before any database")
    void deployWaitsForTheDirectory() throws SQLException {
        deploy(Map.of("elioo.tenancy.directory.source", "kafka",
                "spring.kafka.bootstrap-servers", "127.0.0.1:1",
                "elioo.migrate.directory-timeout", "1s"));

        assertThat(EXITS).containsExactly(1);
        assertThat(planLines()).containsExactly("Migrate deploy: tenant directory not caught up, timeoutMs=1000");
        assertThat(exists(SHARED, "platform.databasechangelog")).isFalse();
    }

    @Test
    @DisplayName("steps run after each database's ref/ and platform/, and after each tenant schema, as the migrator")
    void stepsRunPerDatabaseAndPerSchema() {
        deploy(RecordingSteps.class);

        assertThat(EXITS).containsExactly(0);
        String migrator = TenancySql.MIGRATOR_LOGIN;
        assertThat(STEPS.subList(0, 2)).containsExactlyInAnyOrder(
                "database:" + SHARED + ":" + migrator + ":table=true",
                "database:" + OWN + ":" + migrator + ":table=true");
        assertThat(STEPS.subList(2, STEPS.size())).containsExactlyInAnyOrderElementsOf(allTenants().stream()
                .map(slug -> {
                    String schema = "t_" + slug.replace('-', '_');
                    return "schema:" + slug + ":" + schema + ":" + migrator + ":table=true";
                })
                .toList());
    }

    @Test
    @DisplayName("a step that throws for one schema fails that schema only, by the exception's class, and exits 1")
    void failingTenantStepFailsThatSchemaOnly() {
        deploy(FailingForBeta.class);

        assertThat(EXITS).containsExactly(1);
        Map<String, List<String>> tenants = tenantLines();
        assertThat(tenants.get("beta").subList(0, 2)).containsExactly(SHARED, "failed");
        assertThat(tenants.get("beta").get(3)).isEqualTo("SQLException");
        allTenants().stream().filter(slug -> !slug.equals("beta")).forEach(slug ->
                assertThat(tenants.get(slug).get(1)).as(slug).isEqualTo("succeeded"));
        assertThat(planLines()).noneMatch(line -> line.contains("4711"));
        assertThat(planLines().getLast()).matches("Migrate deploy: schemas=6, succeeded=5, failed=1, ms=\\d+");
    }

    @Test
    @DisplayName("a removed tenant's schema is not migrated")
    void removedTenantIsNotMigrated() throws SQLException {
        deploy(OmegaRemoved.class);

        assertThat(EXITS).containsExactly(0);
        assertThat(tenantLines()).doesNotContainKey("omega");
        assertThat(exists(SHARED, "t_omega.migrate_probe")).isFalse();
        assertThat(exists(SHARED, "t_alpha.migrate_probe")).isTrue();
        assertThat(planLines().getLast()).matches("Migrate deploy: schemas=5, succeeded=5, failed=0, ms=\\d+");
    }
}
