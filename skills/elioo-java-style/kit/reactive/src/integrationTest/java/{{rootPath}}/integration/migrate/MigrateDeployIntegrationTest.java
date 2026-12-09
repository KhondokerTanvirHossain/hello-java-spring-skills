package {{root}}.integration.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseAutoConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.test.context.DynamicPropertyRegistry;

import {{root}}.core.migrate.ExportRefusal;
import {{root}}.core.migrate.MigrateProperties;
import {{root}}.core.migrate.MigrateRunner;
import {{root}}.core.migrate.MigrationPlan;
import {{root}}.core.migrate.MigrationStep;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.TestTenancy;
import {{root}}.integration.security.TestJwts;
import {{root}}.integration.security.TestPublicRoute;
import {{root}}.integration.security.TestSecurityConfig;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The migrate run mode on the reactive stack (P51): {@code --elioo.migrate=deploy} applies the service's
 * changelogs as the migrator and exits, with no web server, no listener and no background job. Each test
 * runs the real application ({@link SpringApplication}) against a database of its own on the shared
 * Postgres, the app as {@code test} and Liquibase as the migrator login; the exit is recorded, never
 * {@code System.exit}. The reactive stack's test of the same name asks the same questions.
 */
@DisplayName("Migrate deploy on the reactive stack")
@DisabledIf(value = "{{root}}.integration.TestTenancy#servesTenants",
        disabledReason = "With tenancy there is no master changelog: MigrateTenantsIntegrationTest covers deploy (P51)")
class MigrateDeployIntegrationTest {

    private static final String SCHEMA = "{{schema}}";
    private static final String MIGRATOR = "migrator_it";
    private static final String MIGRATOR_PASSWORD = "migrator-secret";
    private static final String SLICE_TABLE = SCHEMA + ".idempotency_key";

    /** What the test steps saw, in the order they were called. */
    private static final List<String> STEPS = new CopyOnWriteArrayList<>();
    private static final List<Integer> EXITS = new CopyOnWriteArrayList<>();
    /** What a step saw of the running context. */
    private static final List<String> CONTEXT = new CopyOnWriteArrayList<>();

    private final Logger planLog = (Logger) LoggerFactory.getLogger("{{root}}.core.migrate.SingleSchemaMigrationPlan");
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger exportLog = (Logger) LoggerFactory.getLogger("{{root}}.core.migrate.ExportRefusal");
    private final ListAppender<ILoggingEvent> refusalLog = new ListAppender<>();
    private final List<String> extraArguments = new ArrayList<>();
    private String database;

    @BeforeAll
    static void migratorLogin() throws SQLException {
        try (Connection admin = admin(null); Statement statement = admin.createStatement()) {
            statement.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '" + MIGRATOR
                    + "') THEN CREATE ROLE " + MIGRATOR + " LOGIN PASSWORD '" + MIGRATOR_PASSWORD + "'; END IF; END $$");
        }
    }

    @BeforeEach
    void freshDatabase() throws SQLException {
        database = "migrate_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = admin(null); Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + database + " OWNER " + MIGRATOR);
        }
        STEPS.clear();
        EXITS.clear();
        CONTEXT.clear();
    }

    @AfterEach
    void detach() {
        planLog.detachAppender(logged);
        exportLog.detachAppender(refusalLog);
    }

    // --- the database ----------------------------------------------------------------------------

    private static String url(String database) {
        return "jdbc:postgresql://" + AbstractIntegrationTest.POSTGRES.getHost() + ":"
                + AbstractIntegrationTest.POSTGRES.getMappedPort(5432) + "/"
                + (database == null ? AbstractIntegrationTest.POSTGRES.getDatabaseName() : database);
    }

    private static Connection admin(String database) throws SQLException {
        return DriverManager.getConnection(url(database), AbstractIntegrationTest.POSTGRES.getUsername(),
                AbstractIntegrationTest.POSTGRES.getPassword());
    }

    private boolean tableExists(String qualified) throws SQLException {
        try (Connection connection = admin(database); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT to_regclass('" + qualified + "') IS NOT NULL")) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    private void run(String sql) throws SQLException {
        try (Connection connection = admin(database); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    // --- the application -------------------------------------------------------------------------

    /** The service's own settings for a run against {@link #database}, as command-line arguments. */
    private List<String> arguments(String... more) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.r2dbc.url=r2dbc:postgresql://" + AbstractIntegrationTest.POSTGRES.getHost() + ":"
                        + AbstractIntegrationTest.POSTGRES.getMappedPort(5432) + "/" + database,
                "--spring.r2dbc.username=" + AbstractIntegrationTest.POSTGRES.getUsername(),
                "--spring.r2dbc.password=" + AbstractIntegrationTest.POSTGRES.getPassword(),
                "--spring.liquibase.url=" + url(database),
                "--spring.liquibase.user=" + AbstractIntegrationTest.POSTGRES.getUsername(),
                "--spring.liquibase.password=" + AbstractIntegrationTest.POSTGRES.getPassword(),
                "--elioo.migrate.username=" + MIGRATOR,
                "--elioo.migrate.password=" + MIGRATOR_PASSWORD,
                "--spring.security.oauth2.resourceserver.jwt.audiences=" + TestJwts.AUDIENCE,
                "--elioo.security.roles=" + String.join(",", AbstractIntegrationTest.serviceRoles()) + ","
                        + String.join(",", AbstractIntegrationTest.KIT_TEST_ROLES),
                "--spring.profiles.active=test,integration",
                "--management.tracing.export.otlp.enabled=false",
                "--management.otlp.metrics.export.enabled=false"));
        // The tenancy layer points the tenant directory at a file; without tenancy this registers nothing.
        TestTenancy.properties(new DynamicPropertyRegistry() {
            @Override
            public void add(String name, java.util.function.Supplier<Object> valueSupplier) {
                args.add("--" + name + "=" + valueSupplier.get());
            }
        });
        args.addAll(List.of(more));
        return args;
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

    /** The exit goes to {@link #EXITS}; the service's own runner would end the JVM. */
    @Configuration(proxyBeanMethods = false)
    static class RecordedExit {
        @Bean
        MigrateRunner migrateRunner(MigrateProperties properties, MigrationPlan plan,
                ConfigurableApplicationContext context) {
            return new MigrateRunner(properties, plan, context, EXITS::add);
        }
    }

    /** The exit of the refusal goes to {@link #EXITS}; the service's own would end the JVM. */
    @Configuration(proxyBeanMethods = false)
    static class RecordedRefusal {
        @Bean
        ExportRefusal exportRefusal(ConfigurableApplicationContext context) {
            return new ExportRefusal(context, EXITS::add);
        }
    }

    /** What the migrator saw of the context it runs in, and nothing else. */
    @Configuration(proxyBeanMethods = false)
    static class LookAround {
        @Bean
        MigrationStep lookAround(ApplicationContext context) {
            return (migrator, alias) -> {
                CONTEXT.add(context instanceof WebServerApplicationContext ? "web server" : "no web server");
                for (String name : List.of("outboxRelay", "idempotencyKeyExpiry", "reactiveFlagRefresher", "flagRegistrar",
                        "republishRunner")) {
                    if (context.containsBean(name)) {
                        CONTEXT.add(name);
                    }
                }
            };
        }
    }

    /** Two steps, the second declared first: {@code @Order} says which runs first. */
    @Configuration(proxyBeanMethods = false)
    static class TwoSteps {
        @Bean
        @Order(2)
        MigrationStep second() {
            return recording("second");
        }

        @Bean
        @Order(1)
        MigrationStep first() {
            return recording("first");
        }

        private static MigrationStep recording(String name) {
            return (migrator, alias) -> {
                try (Statement statement = migrator.createStatement();
                        ResultSet rs = statement.executeQuery(
                                "SELECT current_user, to_regclass('" + SLICE_TABLE + "') IS NOT NULL")) {
                    rs.next();
                    STEPS.add(name + ":" + alias + ":" + rs.getString(1) + ":table=" + rs.getBoolean(2));
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class FailingStep {
        @Bean
        MigrationStep failing() {
            return (migrator, alias) -> {
                throw new SQLException("a step that cannot finish, with a value in its message: 4711");
            };
        }
    }

    /** The service, run as {@code java -jar service.jar <arguments>}, closed when its runner exits. */
    private void migrate(String mode, Class<?>... steps) {
        List<Class<?>> sources = new ArrayList<>();
        sources.add(RecordedExit.class);
        sources.addAll(List.of(steps));
        sources.addAll(List.of(TestSecurityConfig.class, TestPublicRoute.class,
                {{root}}.{{Application}}.class));
        SpringApplication application = new SpringApplication(sources.toArray(Class<?>[]::new));
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("integrationTestsOut",
                new IntegrationTestsOut()));
        // Boot resets Logback as the run starts, which stops and drops an appender added before it: attach once it is set up.
        application.addInitializers(context -> {
            logged.start();
            planLog.addAppender(logged);
        });
        List<String> args = arguments("--elioo.migrate=" + mode);
        args.addAll(extraArguments);
        try (ConfigurableApplicationContext context = application.run(args.toArray(String[]::new))) {
            assertThat(context).isNotNull();
        }
    }

    /** The service run as {@code java -jar service.jar --elioo.export=<slug>}, closed when its runner exits. */
    private void export(String slug) {
        SpringApplication application = new SpringApplication(RecordedRefusal.class, TestSecurityConfig.class,
                TestPublicRoute.class, {{root}}.{{Application}}.class);
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("integrationTestsOut",
                new IntegrationTestsOut()));
        application.addInitializers(context -> {
            refusalLog.start();
            exportLog.addAppender(refusalLog);
        });
        List<String> args = arguments("--elioo.export=" + slug);
        try (ConfigurableApplicationContext context = application.run(args.toArray(String[]::new))) {
            assertThat(context).isNotNull();
        }
    }

    private List<String> planLines(Level level) {
        return logged.list.stream().filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    // --- the tests -------------------------------------------------------------------------------

    @Test
    @DisplayName("deploy applies the master changelog to a fresh database, reports it, and exits 0")
    void deployAppliesTheMasterAndExits0() throws SQLException {
        assertThat(tableExists(SLICE_TABLE)).isFalse();

        migrate("deploy");

        assertThat(EXITS).containsExactly(0);
        assertThat(tableExists(SLICE_TABLE)).isTrue();
        assertThat(planLines(Level.INFO)).hasSize(2);
        assertThat(planLines(Level.INFO).get(0)).startsWith("Migrated: database=main, status=succeeded, changesets=")
                .doesNotContain("changesets=0, ");
        assertThat(planLines(Level.INFO).get(1)).startsWith("Migrate deploy: schemas=1, succeeded=1, failed=0, ms=");
    }

    private static final String MASTER = "db/changelog/db.changelog-master.yaml";

    /** A master changelog of two changesets, one in the Liquibase context {@code main} and one in {@code tenancy-only}. */
    private static final String CONTEXT_MASTER = """
            databaseChangeLog:
              - changeSet:
                  id: in-main
                  author: it
                  context: main
                  changes:
                    - sql:
                        sql: CREATE TABLE context_main (id int)
              - changeSet:
                  id: in-tenancy-only
                  author: it
                  context: tenancy-only
                  changes:
                    - sql:
                        sql: CREATE TABLE context_tenancy_only (id int)
            """;

    /** Answers the master changelog's name with {@link #CONTEXT_MASTER}; every other resource is the application's. */
    private static final class ContextMasterLoader extends ClassLoader {
        private final URL master;

        ContextMasterLoader(ClassLoader parent, URL master) {
            super(parent);
            this.master = master;
        }

        @Override
        public URL getResource(String name) {
            return MASTER.equals(name) ? master : super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws java.io.IOException {
            return MASTER.equals(name) ? Collections.enumeration(List.of(master)) : super.getResources(name);
        }

        @Override
        public java.io.InputStream getResourceAsStream(String name) {
            try {
                return MASTER.equals(name) ? master.openStream() : super.getResourceAsStream(name);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    /** Deploys {@link #CONTEXT_MASTER}, as the service's master changelog, with the given extra arguments. */
    private void deployContextMaster(String... more) throws Exception {
        Path file = Files.createTempFile("context-master", ".yaml");
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        try {
            Files.writeString(file, CONTEXT_MASTER);
            thread.setContextClassLoader(new ContextMasterLoader(before, file.toUri().toURL()));
            extraArguments.addAll(List.of(more));
            migrate("deploy");
        } finally {
            thread.setContextClassLoader(before);
            Files.deleteIfExists(file);
        }
    }

    @Test
    @DisplayName("deploy applies only the changesets of spring.liquibase.contexts; with the property unset, every context")
    void deployHonoursLiquibaseContexts() throws Exception {
        deployContextMaster("--spring.liquibase.contexts=main");

        assertThat(EXITS).containsExactly(0);
        assertThat(tableExists("context_main")).isTrue();
        assertThat(tableExists("context_tenancy_only")).isFalse();
        assertThat(planLines(Level.INFO).get(0)).contains("status=succeeded, changesets=1, ");

        // The second changeset of the same database runs once the context is no longer restricted.
        EXITS.clear();
        extraArguments.clear();
        deployContextMaster();

        assertThat(EXITS).containsExactly(0);
        assertThat(tableExists("context_tenancy_only")).isTrue();
    }

    @Test
    @DisplayName("a second deploy changes nothing: changesets=0, exit 0")
    void secondDeployRunsNoChangeset() {
        migrate("deploy");
        logged.list.clear();
        EXITS.clear();

        migrate("deploy");

        assertThat(EXITS).containsExactly(0);
        assertThat(planLines(Level.INFO).get(0)).contains("status=succeeded, changesets=0, ");
    }

    @Test
    @DisplayName("a migrate run has no web server and starts no relay, no purge, no flag job and no republish runner")
    void noWebServerNoListenersNoRelayInMigrateMode() {
        migrate("deploy", LookAround.class);

        assertThat(EXITS).containsExactly(0);
        assertThat(CONTEXT).containsExactly("no web server");
    }

    @Test
    @DisplayName("a changeset that fails exits 1, names the error's class and never its message")
    void failingChangesetExits1() throws SQLException {
        run("CREATE SCHEMA " + SCHEMA);
        run("CREATE TABLE " + SLICE_TABLE + " (already_here int)");

        migrate("deploy");

        assertThat(EXITS).containsExactly(1);
        assertThat(planLines(Level.ERROR)).hasSize(1);
        assertThat(planLines(Level.ERROR).get(0)).startsWith("Migrated: database=main, status=failed, error=")
                .doesNotContain("already exists");
        assertThat(planLines(Level.INFO)).containsExactly(
                planLines(Level.INFO).get(0));
        assertThat(planLines(Level.INFO).get(0)).startsWith("Migrate deploy: schemas=1, succeeded=0, failed=1, ms=");
    }

    @Test
    @DisplayName("with LIQUIBASE_AT_STARTUP=false the app applies nothing at start-up; by default it does")
    void appWithLiquibaseAtStartupFalseAppliesNothing() throws SQLException {
        startUpLiquibase("--LIQUIBASE_AT_STARTUP=false");
        assertThat(tableExists(SLICE_TABLE)).isFalse();

        startUpLiquibase();
        assertThat(tableExists(SLICE_TABLE)).isTrue();
    }

    /** The service's own settings run through Boot's Liquibase, as a service that starts up does. */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(LiquibaseAutoConfiguration.class)
    static class StartUpLiquibase {
    }

    private void startUpLiquibase(String... more) {
        SpringApplication application = new SpringApplication(StartUpLiquibase.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        List<String> args = arguments(more);
        try (ConfigurableApplicationContext context = application.run(args.toArray(String[]::new))) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    @Test
    @DisplayName("the steps run after the changelogs, in @Order, with the alias main, as the migrator")
    void migrateCallsStepsAfterChangelogs() {
        migrate("deploy", TwoSteps.class);

        assertThat(EXITS).containsExactly(0);
        assertThat(STEPS).containsExactly(
                "first:main:" + MIGRATOR + ":table=true",
                "second:main:" + MIGRATOR + ":table=true");
    }

    @Test
    @DisplayName("--elioo.export without the tenancy layer is refused: ERROR, no export, exit 2")
    void exportWithoutTenancyExits2() {
        export("alpha");

        assertThat(EXITS).containsExactly(2);
        assertThat(refusalLog.list).extracting(ILoggingEvent::getLevel).containsExactly(Level.ERROR);
        assertThat(refusalLog.list.get(0).getFormattedMessage()).isEqualTo(
                "elioo.export needs the tenancy layer: this service exports nothing");
    }

    @Test
    @DisplayName("a step that throws exits 1 and logs its class, not its message")
    void failingStepExits1() {
        migrate("deploy", FailingStep.class);

        assertThat(EXITS).containsExactly(1);
        assertThat(planLines(Level.ERROR)).hasSize(1);
        assertThat(planLines(Level.ERROR).get(0)).startsWith("Migrated: database=main, status=failed, error=SQLException")
                .doesNotContain("4711");
    }
}
