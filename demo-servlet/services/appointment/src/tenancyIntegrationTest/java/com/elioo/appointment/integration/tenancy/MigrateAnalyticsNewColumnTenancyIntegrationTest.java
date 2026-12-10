package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.elioo.appointment.core.analytics.Allowlist;
import com.elioo.appointment.core.analytics.CdcMigrationStep;
import com.elioo.appointment.core.analytics.CdcSettings;
import com.elioo.appointment.core.migrate.MigrationStep;
import com.elioo.appointment.core.migrate.MigrationSteps;
import com.elioo.appointment.core.tenancy.MigrationResult;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.core.tenancy.TenantSchemaMigrator;

/**
 * A release that adds a column in a tenant changeset and to the allowlist together (P52, R-M1): the deploy runs
 * {@code afterDatabase} (the publication step) before any tenant changelog, so the allowlist names a column no tenant
 * schema has yet, and then each tenant's changelog adds it. Release 1 publishes {@code cdc_probe(id, label)} from every
 * tenant schema; release 2's changelog adds {@code note} and {@code hidden} and its allowlist adds {@code note}. The
 * migrate must succeed, and every tenant schema, in both databases, must then publish and grant {@code id},
 * {@code label} and {@code note}, and not {@code hidden}. The steps are the real ones, run by the real
 * {@link TenantSchemaMigrator}, as the migrator, over databases bootstrapped as a DBA does; no Spring context.
 */
@DisplayName("Migrate with analytics on, a column added in one release with tenancy")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
class MigrateAnalyticsNewColumnTenancyIntegrationTest {

    private static final String SHARED = TenancySql.SHARED_ALIAS;
    private static final String OWN = TenancySql.OWN_ALIAS;
    private static final Map<String, List<String>> PLACED = Map.of(SHARED, List.of("alpha", "north-clinic"), OWN, List.of("delta"));
    private static final String ADDENDUM = "db/analytics/bootstrap-analytics.sql";
    private static final String RELEASE_1 = "db/changelog/tenant-analytics/db.changelog-tenant-analytics-1.yaml";
    private static final String RELEASE_2 = "db/changelog/tenant-analytics/db.changelog-tenant-analytics-2.yaml";
    private static final String LOGIN = "cdc_" + TenancySql.SERVICE.replace('-', '_');
    private static final String PUBLICATION = "analytics_" + TenancySql.SERVICE.replace('-', '_');

    private final Map<String, String> databases = new LinkedHashMap<>();

    @BeforeEach
    void freshDatabases() throws SQLException {
        databases.put(SHARED, TenancySql.freshDatabase("analytics_column_shared"));
        databases.put(OWN, TenancySql.freshDatabase("analytics_column_own"));
        TenancySql.provision(databases.get(SHARED), PLACED.get(SHARED).toArray(String[]::new));
        TenancySql.provision(databases.get(OWN), PLACED.get(OWN).toArray(String[]::new));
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

    /** One deploy: each database's shared changelogs and steps, then each tenant's changelog and step. */
    private void deploy(String changelog, String... columns) {
        CdcSettings settings = new CdcSettings(true, TenancySql.SERVICE, TenancySql.CONTEXT, "main", "cdc-secret", "attribute");
        Allowlist allowlist = new Allowlist(1, Map.of("cdc_probe", new Allowlist.Table(List.of(columns), List.of(), Map.of())));
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("cdcMigrationStep", new CdcMigrationStep(Optional.of(allowlist), settings, true, SHARED));
        TenantSchemaMigrator migrator = new TenantSchemaMigrator(TenancySql.tenancy(databases), TenancySql.migrate(2),
                TenancySql.SERVICE, Clock.systemUTC(), new MigrationSteps(beans.getBeanProvider(MigrationStep.class)), changelog);
        PLACED.forEach((alias, slugs) -> {
            migrator.migrateShared(alias);
            for (String slug : slugs) {
                MigrationResult result = migrator.migrateTenant(TenancySql.tenant(slug, alias));
                assertThat(result.status()).as(slug + ": " + result.error()).isEqualTo(MigrationResult.Status.SUCCEEDED);
            }
        });
    }

    private List<String> published(String alias, String slug) throws SQLException {
        try (Connection connection = TenancySql.superuser(databases.get(alias)); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT attnames FROM pg_publication_tables WHERE pubname = '"
                        + PUBLICATION + "' AND schemaname = '" + TenantNames.schema(slug) + "' AND tablename = 'cdc_probe'")) {
            assertThat(rs.next()).as(slug + " is published").isTrue();
            Array names = rs.getArray(1);
            List<String> columns = new ArrayList<>();
            for (Object name : (Object[]) names.getArray()) {
                columns.add(name.toString());
            }
            return columns;
        }
    }

    private boolean canSelect(String alias, String slug, String column) throws SQLException {
        try (Connection connection = TenancySql.superuser(databases.get(alias)); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT has_column_privilege('" + LOGIN + "', '"
                        + TenantNames.schema(slug) + ".cdc_probe', '" + column + "', 'SELECT')")) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    @Test
    @DisplayName("a tenant changeset and the allowlist adding a column together migrate, publish and grant it in every schema")
    void aColumnAddedByChangesetAndAllowlistTogether() throws SQLException {
        deploy(RELEASE_1, "id", "label");
        PLACED.forEach((alias, slugs) -> slugs.forEach(slug -> {
            try {
                assertThat(published(alias, slug)).as(slug + " after release 1").containsExactlyInAnyOrder("id", "label");
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }));

        deploy(RELEASE_2, "id", "label", "note");

        for (Map.Entry<String, List<String>> placed : PLACED.entrySet()) {
            for (String slug : placed.getValue()) {
                assertThat(published(placed.getKey(), slug)).as(slug + " publishes").containsExactlyInAnyOrder("id", "label", "note");
                assertThat(canSelect(placed.getKey(), slug, "note")).as(slug + " grants note").isTrue();
                assertThat(canSelect(placed.getKey(), slug, "label")).as(slug + " still grants label").isTrue();
                assertThat(canSelect(placed.getKey(), slug, "hidden")).as(slug + " never grants hidden").isFalse();
            }
        }
    }

    @Test
    @DisplayName("a deploy that changes nothing leaves the published columns as they were")
    void aSecondDeployOfTheSameReleaseChangesNothing() throws SQLException {
        deploy(RELEASE_2, "id", "label", "note");

        deploy(RELEASE_2, "id", "label", "note");

        for (Map.Entry<String, List<String>> placed : PLACED.entrySet()) {
            for (String slug : placed.getValue()) {
                assertThat(published(placed.getKey(), slug)).as(slug).containsExactlyInAnyOrder("id", "label", "note");
            }
        }
    }
}
