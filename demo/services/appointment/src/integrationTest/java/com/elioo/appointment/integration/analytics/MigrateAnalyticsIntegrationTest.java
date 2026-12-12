package com.elioo.appointment.integration.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.test.context.DynamicPropertyRegistry;

import com.elioo.appointment.core.analytics.Allowlist;
import com.elioo.appointment.core.migrate.MigrateProperties;
import com.elioo.appointment.core.migrate.MigrateRunner;
import com.elioo.appointment.core.migrate.MigrationPlan;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.TestTenancy;
import com.elioo.appointment.integration.security.TestJwts;
import com.elioo.appointment.integration.security.TestPublicRoute;
import com.elioo.appointment.integration.security.TestSecurityConfig;

/**
 * The analytics step is wired into the migrate run (P52): {@code --elioo.migrate=deploy} with
 * {@code ANALYTICS_ENABLED=true} and a CDC password leaves the publication {@code analytics_<service>} on the
 * service's allowlisted table and the login {@code cdc_<service>} behind, and without the setting it leaves neither. The
 * run is the real application against a database of its own, the app as {@code test} and Liquibase as a migrator
 * the DBA's analytics addendum ({@code db/analytics/bootstrap-analytics.sql}) has widened, as a deploy's migrator is;
 * the exit is recorded, never {@code System.exit}.
 */
@DisplayName("Migrate deploy with analytics on the reactive stack")
@DisabledIf(value = "com.elioo.appointment.integration.TestTenancy#servesTenants",
        disabledReason = "With tenancy there is no master changelog: CdcMigrationStepIntegrationTest covers the tenant path (P52)")
class MigrateAnalyticsIntegrationTest {

    private static final String SCHEMA = "appointment";
    private static final String MIGRATOR = "migrator_appointment";
    private static final String ADDENDUM = "db/analytics/bootstrap-analytics.sql";
    private static final String MIGRATOR_PASSWORD = "migrator-secret";
    private static final String SERVICE = "wiring-test";
    private static final List<Integer> EXITS = new CopyOnWriteArrayList<>();

    private String database;

    /**
     * The migrator as a deploy has it: a plain login (what the tenancy bootstrap makes) that the DBA's analytics addendum
     * then widens, and nothing more. The addendum is the file the kit ships, run as the container's superuser.
     */
    @BeforeAll
    static void migratorLogin() throws SQLException {
        try (Connection admin = admin(null); Statement statement = admin.createStatement()) {
            statement.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '" + MIGRATOR
                    + "') THEN CREATE ROLE " + quoted(MIGRATOR) + " LOGIN; END IF; END $$");
            statement.execute("ALTER ROLE " + quoted(MIGRATOR) + " PASSWORD '" + MIGRATOR_PASSWORD + "'");
        }
    }

    @BeforeEach
    void freshDatabase() throws SQLException {
        database = "analytics_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = admin(null); Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + database + " OWNER " + quoted(MIGRATOR));
        }
        try (Connection admin = admin(database); Statement statement = admin.createStatement()) {
            statement.execute(addendum());
        }
        EXITS.clear();
    }

    private static String addendum() {
        try (java.io.InputStream in = MigrateAnalyticsIntegrationTest.class.getClassLoader().getResourceAsStream(ADDENDUM)) {
            assertThat(in).as(ADDENDUM + " is on the classpath").isNotNull();
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A login as a quoted SQL identifier, as the addendum writes it: a service's name may hold a {@code -}. */
    private static String quoted(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    private static String url(String database) {
        return "jdbc:postgresql://" + AbstractIntegrationTest.POSTGRES.getHost() + ":"
                + AbstractIntegrationTest.POSTGRES.getMappedPort(5432) + "/"
                + (database == null ? AbstractIntegrationTest.POSTGRES.getDatabaseName() : database);
    }

    private static Connection admin(String database) throws SQLException {
        return DriverManager.getConnection(url(database), AbstractIntegrationTest.POSTGRES.getUsername(),
                AbstractIntegrationTest.POSTGRES.getPassword());
    }

    private boolean exists(String sql) throws SQLException {
        try (Connection connection = admin(database); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            return rs.next();
        }
    }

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
                "--elioo.analytics.service=" + SERVICE,
                "--spring.security.oauth2.resourceserver.jwt.audiences=" + TestJwts.AUDIENCE,
                "--elioo.security.roles=" + String.join(",", AbstractIntegrationTest.serviceRoles()) + ","
                        + String.join(",", AbstractIntegrationTest.KIT_TEST_ROLES),
                "--spring.profiles.active=test,integration",
                "--management.tracing.export.otlp.enabled=false",
                "--management.otlp.metrics.export.enabled=false"));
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
            return reader.getClassMetadata().getClassName().startsWith("com.elioo.appointment.integration.");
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

    private void migrate(String... more) {
        SpringApplication application = new SpringApplication(RecordedExit.class, TestSecurityConfig.class,
                TestPublicRoute.class, com.elioo.appointment.AppointmentApplication.class);
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("integrationTestsOut",
                new IntegrationTestsOut()));
        List<String> args = arguments(more);
        args.add("--elioo.migrate=deploy");
        try (ConfigurableApplicationContext context = application.run(args.toArray(String[]::new))) {
            assertThat(context).isNotNull();
        }
    }

    @Test
    @DisplayName("with analytics on, a deploy leaves the publication on the allowlisted table and the CDC login")
    void deployKeepsThePublicationAndTheLogin() throws SQLException {
        migrate("--elioo.analytics.enabled=true", "--elioo.analytics.cdc-password=cdc-secret");

        assertThat(EXITS).containsExactly(0);
        for (String table : Allowlist.fromClasspath().orElseThrow().tables().keySet()) {
            assertThat(exists("SELECT 1 FROM pg_publication_tables WHERE pubname = 'analytics_wiring_test'"
                    + " AND schemaname = '" + SCHEMA + "' AND tablename = '" + table + "'")).as(table).isTrue();
        }
        assertThat(exists("SELECT 1 FROM pg_roles WHERE rolname = 'cdc_wiring_test' AND rolcanlogin")).isTrue();
        assertThat(exists("SELECT 1 FROM platform.cdc_heartbeat WHERE id = 'main'")).isTrue();
    }

    @Test
    @DisplayName("with analytics on and no password, the deploy fails and exits 1")
    void deployWithoutThePasswordFails() throws SQLException {
        migrate("--elioo.analytics.enabled=true");

        assertThat(EXITS).containsExactly(1);
        assertThat(exists("SELECT 1 FROM pg_publication WHERE pubname = 'analytics_wiring_test'")).isFalse();
    }

    @Test
    @DisplayName("with analytics off, a deploy publishes nothing")
    void deployWithAnalyticsOffPublishesNothing() throws SQLException {
        migrate();

        assertThat(EXITS).containsExactly(0);
        assertThat(exists("SELECT 1 FROM pg_publication WHERE pubname = 'analytics_wiring_test'")).isFalse();
        // The login is the cluster's, and an earlier test's deploy may have made it: the heartbeat row is this database's.
        assertThat(exists("SELECT 1 FROM platform.cdc_heartbeat")).isFalse();
    }
}
