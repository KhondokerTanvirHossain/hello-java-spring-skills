package com.elioo.analytics.integration.appointmentsperdoctorday;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.elioo.analytics.appointmentsperdoctorday.adapter.in.schedule.ReportRefreshJob;
import com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.RawLagGauge;
import com.elioo.analytics.core.migrate.MigrateProperties;
import com.elioo.analytics.core.migrate.MigrateRunner;
import com.elioo.analytics.core.migrate.MigrationPlan;
import com.elioo.analytics.core.migrate.SingleSchemaMigrationPlan;
import com.elioo.analytics.integration.TestTenancy;
import com.elioo.analytics.integration.security.TestJwts;
import com.elioo.analytics.integration.security.TestPublicRoute;
import com.elioo.analytics.integration.security.TestSecurityConfig;

/**
 * The analytics service's deploy (P52, R-8b, plan 1's migrate run mode): {@code --elioo.migrate=deploy} applies the master
 * changelog as {@code migrator_analytics} to the database the init script sets up, and exits 0, in each Liquibase context
 * ({@code single} and {@code tenancy}). The database is owned by the migrator: the deploy, which creates the schemas
 * and Liquibase's own tables, has no other right to do it, and on a database someone else owns it exits 1. Each test
 * runs the real application ({@link SpringApplication}) on a database of its own on a Postgres of its own; the exit is
 * recorded, never {@code System.exit}. A deploy starts no scheduled work: neither {@code ReportRefreshJob} nor
 * {@code RawLagGauge} is a bean of the run ({@code @NotMigrating}). The servlet stack's test of the same name asks
 * the same questions.
 */
@Testcontainers
@DisplayName("Analytics migrate deploy on the reactive stack")
class AnalyticsMigrateDeployIntegrationTest {

    private static final Path INIT_SCRIPT = Path.of("src/test/resources/analytics/init-analytics.sql");
    private static final String MIGRATOR = "migrator_analytics";
    private static final String APP = "app_analytics";
    private static final String RAW_APPOINTMENT = "raw.appointment_appointment";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("analytics");

    private static final List<Integer> EXITS = new CopyOnWriteArrayList<>();
    private static final List<Class<?>> PLANS = new CopyOnWriteArrayList<>();
    private static final List<String> SCHEDULED_BEANS = new CopyOnWriteArrayList<>();
    private static int databases;

    private String database;

    @BeforeEach
    void freshDatabase() {
        EXITS.clear();
        PLANS.clear();
        SCHEDULED_BEANS.clear();
        database = "deploy_" + (++databases);
    }

    @Test
    @DisplayName("context single: deploy applies the changelog as the migrator, exits 0, and adds no tenant column")
    void singleDeploy() throws Exception {
        createDatabase(database, true);

        deploy("single");

        assertThat(EXITS).containsExactly(0);
        assertThat(SCHEDULED_BEANS).as("scheduled beans in a migrate run (@NotMigrating)").isEmpty();
        assertThat(count("SELECT count(*) FROM databasechangelog")).as("changesets applied").isPositive();
        assertThat(count("SELECT count(*) FROM information_schema.columns WHERE table_schema IN ('raw', 'report')"
                + " AND column_name = 'tenant_id'")).as("tenant columns in a single-tenant database").isZero();
        assertThat(count("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " WHERE n.nspname IN ('raw', 'report') AND c.relrowsecurity")).as("tables with row-level security").isZero();
        assertThat(count("SELECT count(*) FROM pg_tables WHERE schemaname IN ('raw', 'report', 'analytics')"
                + " AND tableowner = '" + APP + "'")).as("tables the app login owns").isZero();
    }

    @Test
    @DisplayName("context tenancy: deploy applies the changelog as the migrator, exits 0, and forces row-level security")
    void tenancyDeploy() throws Exception {
        createDatabase(database, true);

        deploy("tenancy");

        assertThat(EXITS).containsExactly(0);
        assertThat(PLANS).as("R18: the deploy's plan is the one-schema plan, tenancy or not")
                .containsExactly(SingleSchemaMigrationPlan.class);
        assertThat(SCHEDULED_BEANS).as("scheduled beans in a migrate run (@NotMigrating)").isEmpty();
        assertThat(count("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " WHERE n.nspname = 'raw' AND c.relname = 'appointment_appointment' AND c.relforcerowsecurity"))
                .as(RAW_APPOINTMENT + " has forced row-level security").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM information_schema.columns WHERE table_schema = 'raw'"
                + " AND table_name = 'appointment_appointment' AND column_name = 'tenant_id'")).isEqualTo(1);
    }

    @Test
    @DisplayName("a second deploy changes nothing and exits 0")
    void secondDeployChangesNothing() throws Exception {
        createDatabase(database, true);
        deploy("single");
        long applied = count("SELECT count(*) FROM databasechangelog");

        deploy("single");

        assertThat(EXITS).containsExactly(0, 0);
        assertThat(count("SELECT count(*) FROM databasechangelog")).isEqualTo(applied);
    }

    @Test
    @DisplayName("a database the migrator does not own refuses the deploy: exit 1")
    void databaseOwnedBySomeoneElseExits1() throws Exception {
        createDatabase(database, false);

        deploy("single");

        assertThat(EXITS).containsExactly(1);
        assertThat(count("SELECT count(*) FROM pg_namespace WHERE nspname IN ('raw', 'report', 'analytics')"))
                .as("schemas left behind").isZero();
    }

    // --- the database ----------------------------------------------------------------------------

    private static String url(String name) {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + name;
    }

    /** As the compose stack does it: a database the superuser made, then the init script, as that superuser. */
    private static void createDatabase(String name, boolean ownedByMigrator) throws Exception {
        try (Connection c = DriverManager.getConnection(url("postgres"), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + name);
        }
        try (Connection c = DriverManager.getConnection(url(name), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement()) {
            s.execute(Files.readString(INIT_SCRIPT));
            if (!ownedByMigrator) {
                s.execute("ALTER DATABASE " + name + " OWNER TO " + POSTGRES.getUsername());
            }
        }
    }

    private long count(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url(database), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // --- the application -------------------------------------------------------------------------

    /**
     * The service's own settings for a run against {@link #database}, as command-line arguments; {@code brokerPort} is a
     * port that stays down for the whole run.
     */
    private List<String> arguments(String liquibaseContext, int brokerPort) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.r2dbc.url=r2dbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + database,
                "--spring.r2dbc.username=" + APP,
                "--spring.r2dbc.password=" + APP,
                "--spring.liquibase.url=" + url(database),
                "--elioo.migrate.username=" + MIGRATOR,
                "--elioo.migrate.password=" + MIGRATOR,
                "--spring.liquibase.contexts=" + liquibaseContext,
                "--spring.security.oauth2.resourceserver.jwt.audiences=" + TestJwts.AUDIENCE,
                "--elioo.security.roles=analytics-viewer,analytics-admin,kit-a,kit-b",
                "--spring.profiles.active=test,integration",
                "--management.tracing.export.otlp.enabled=false",
                "--management.otlp.metrics.export.enabled=false"));
        if (TestTenancy.servesTenants()) {
            // Identity-only tenancy: the directory reads the test file, and the broker is never reached.
            args.addAll(List.of(
                    "--elioo.tenancy.directory.source=file",
                    "--elioo.tenancy.directory.file=classpath:tenancy/test-tenants.json",
                    "--spring.kafka.bootstrap-servers=127.0.0.1:" + brokerPort));
        }
        return args;
    }

    /** Keeps the tests' own configurations (this package, every other integration test's) out of the scan. */
    private static final class IntegrationTestsOut extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
            return reader.getClassMetadata().getClassName().startsWith("com.elioo.analytics.integration.");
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

    /**
     * The exit goes to {@link #EXITS}; the service's own runner would end the JVM. Made while the context starts, with
     * every bean defined: records the scheduled beans the run defines in {@link #SCHEDULED_BEANS}, which a migrate run
     * must leave out.
     */
    @Configuration(proxyBeanMethods = false)
    static class RecordedExit {
        @Bean
        MigrateRunner migrateRunner(MigrateProperties properties, MigrationPlan plan, ConfigurableApplicationContext context) {
            PLANS.add(plan.getClass());
            SCHEDULED_BEANS.addAll(List.of(context.getBeanNamesForType(ReportRefreshJob.class, true, false)));
            SCHEDULED_BEANS.addAll(List.of(context.getBeanNamesForType(RawLagGauge.class, true, false)));
            return new MigrateRunner(properties, plan, context, EXITS::add);
        }
    }

    /** The service, run as {@code java -jar service.jar --elioo.migrate=deploy}, closed when its runner exits. */
    private void deploy(String liquibaseContext) throws IOException {
        SpringApplication application = new SpringApplication(RecordedExit.class, TestSecurityConfig.class,
                TestPublicRoute.class, com.elioo.analytics.AnalyticsApplication.class);
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("integrationTestsOut",
                new IntegrationTestsOut()));
        // The broker: bound to 127.0.0.1 and never listening, held for the whole run, so no listener can take the port.
        try (Socket brokerDown = new Socket()) {
            brokerDown.bind(new InetSocketAddress("127.0.0.1", 0));
            List<String> args = arguments(liquibaseContext, brokerDown.getLocalPort());
            args.add("--elioo.migrate=deploy");
            try (ConfigurableApplicationContext context = application.run(args.toArray(String[]::new))) {
                assertThat(context).isNotNull();
            }
        }
    }
}
