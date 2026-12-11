package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.ConfigurableApplicationContext;

import com.elioo.appointment.core.analytics.Allowlist;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;

/**
 * The analytics step on a real tenancy deploy (P52, R-3b): the databases are bootstrapped as a DBA does, plan 1's
 * {@code db/tenancy/bootstrap.sql} (the migrator is a plain login there), then, or not, this layer's
 * {@code db/analytics/bootstrap-analytics.sql}. {@code --elioo.migrate=deploy} then runs as {@code migrator_<service>} with
 * analytics on, over the test directory's tenants in {@code shared-1} and {@code own-1}. With the addendum the run exits 0
 * and every tenant's allowlisted table is in the publication, the CDC login exists, and each database holds its
 * heartbeat; without it the migrator may not create the publication, and the run exits 1 with nothing published. Each
 * test has databases of its own on the shared Postgres; the exit is recorded, never {@code System.exit}.
 */
@DisplayName("Migrate deploy with analytics on, with tenancy")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
class MigrateAnalyticsTenancyIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String SHARED = TenancySql.SHARED_ALIAS;
    private static final String OWN = TenancySql.OWN_ALIAS;
    private static final Map<String, List<String>> PLACED = Map.of(
            SHARED, List.of("alpha", "beta", "north-clinic", "gamma", "omega"),
            OWN, List.of("delta"));
    private static final String ADDENDUM = "db/analytics/bootstrap-analytics.sql";
    private static final String SERVICE = "tenancy-wiring";
    private static final String PUBLICATION = "analytics_tenancy_wiring";
    private static final String REPORTS = "platform.tenant-migration.v1";
    private static final List<Integer> EXITS = new CopyOnWriteArrayList<>();

    @Autowired
    private KafkaProperties kafkaProperties;

    private final Map<String, String> databases = new LinkedHashMap<>();

    @BeforeEach
    void freshDatabases() throws SQLException {
        databases.put(SHARED, TenancySql.freshDatabase("analytics_shared"));
        databases.put(OWN, TenancySql.freshDatabase("analytics_own"));
        TenancySql.provision(databases.get(SHARED), PLACED.get(SHARED).toArray(String[]::new));
        TenancySql.provision(databases.get(OWN), PLACED.get(OWN).toArray(String[]::new));
        ensureTopic(REPORTS, false);
        EXITS.clear();
    }

    /** The DBA's second script, run as the container's superuser in each database. */
    private void addendum() throws SQLException {
        String sql;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(ADDENDUM)) {
            assertThat(in).as(ADDENDUM + " is on the classpath").isNotNull();
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        for (String database : databases.values()) {
            try (Connection superuser = TenancySql.superuser(database); Statement statement = superuser.createStatement()) {
                statement.execute(sql);
            }
        }
    }

    private void deploy() {
        SpringApplication application = MigrateRun.application(EXITS::add, context -> { });
        try (ConfigurableApplicationContext context = application.run(MigrateRun.arguments(databases,
                kafkaProperties.getBootstrapServers(), "deploy", Map.of(
                        "elioo.analytics.enabled", "true",
                        "elioo.analytics.service", SERVICE,
                        "elioo.analytics.cdc-password", "cdc-secret")))) {
            assertThat(context).isNotNull();
        }
    }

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

    @Test
    @DisplayName("with the DBA's addendum, a deploy publishes every tenant's allowlisted tables and leaves the CDC login")
    void deployPublishesEveryTenantsTables() throws SQLException {
        addendum();

        deploy();

        assertThat(EXITS).containsExactly(0);
        for (Map.Entry<String, List<String>> placed : PLACED.entrySet()) {
            for (String slug : placed.getValue()) {
                for (String table : Allowlist.fromClasspath().orElseThrow().tables().keySet()) {
                    assertThat(strings(placed.getKey(), "SELECT 1 FROM pg_publication_tables WHERE pubname = '" + PUBLICATION
                            + "' AND schemaname = 't_" + slug.replace('-', '_') + "' AND tablename = '" + table + "'"))
                            .as(slug + "." + table).hasSize(1);
                }
            }
            assertThat(strings(placed.getKey(), "SELECT 1 FROM pg_roles WHERE rolname = 'cdc_tenancy_wiring' AND rolcanlogin"))
                    .as("login").hasSize(1);
        }
        assertThat(strings(SHARED, "SELECT id FROM platform.cdc_heartbeat")).containsExactly("main");
        assertThat(strings(OWN, "SELECT id FROM platform.cdc_heartbeat")).containsExactly(OWN);
    }

    @Test
    @DisplayName("with plan 1's bootstrap alone, the migrator may not publish: the deploy exits 1 and publishes nothing")
    void deployWithoutTheAddendumFails() throws SQLException {
        // Roles are cluster-wide: an earlier test's addendum run left these attributes on the migrator.
        try (Connection superuser = TenancySql.superuser(databases.get(SHARED)); Statement statement = superuser.createStatement()) {
            statement.execute("ALTER ROLE " + TenancySql.quote(TenancySql.MIGRATOR_LOGIN) + " NOCREATEROLE NOREPLICATION");
        }
        deploy();

        assertThat(EXITS).containsExactly(1);
        for (String alias : PLACED.keySet()) {
            assertThat(strings(alias, "SELECT 1 FROM pg_publication WHERE pubname = '" + PUBLICATION + "'"))
                    .as("publication in " + alias).isEmpty();
        }
    }
}
