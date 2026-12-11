package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.tenancy.MigrationResult;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.core.tenancy.TenantSchemaMigrator;
import com.elioo.appointment.integration.tenancy.TenancySql;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * The changelogs split by where they apply (GUIDE §10, P51): {@code tenant/} to every tenant schema, {@code ref/} and
 * {@code platform/} once per database. Each test takes two databases of its own on the shared container, bootstrapped,
 * with alpha and beta provisioned in the first and delta in the second, and migrates them through
 * {@link TenantSchemaMigrator}, as the migrator. The tenant changelog is {@link TenancySql#TEST_TENANT_CHANGELOG}: the
 * service's own, then one probe table, so the questions have an answer while the service's has no changeset yet; once
 * the slices move into it, every one of theirs is applied, counted and rolled back here too.
 */
@DisplayName("Tenant changelog migration")
class TenantChangelogMigrationTest {

    private static final String FIRST = "shared-1";
    private static final String SECOND = "own-1";
    private static final String CONTEXT = TenancySql.CONTEXT;

    private final Map<String, String> databases = new LinkedHashMap<>();
    private TenantSchemaMigrator migrator;

    @BeforeEach
    void freshDatabases() throws SQLException {
        databases.put(FIRST, TenancySql.freshDatabase("changelog"));
        databases.put(SECOND, TenancySql.freshDatabase("changelog"));
        TenancySql.provision(databases.get(FIRST), "alpha", "beta");
        TenancySql.provision(databases.get(SECOND), "delta");
        migrator = TenancySql.migrator(databases);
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

    private long count(String alias, String sql) throws SQLException {
        return Long.parseLong(strings(alias, sql).getFirst());
    }

    private List<String> tables(String alias, String schema) throws SQLException {
        return strings(alias, "SELECT table_name FROM information_schema.tables WHERE table_schema = '" + schema
                + "' ORDER BY table_name");
    }

    private long applied(String alias, String schema) throws SQLException {
        return count(alias, "SELECT count(*) FROM " + schema + ".databasechangelog");
    }

    private MigrationResult migrate(String slug, String alias) {
        return migrator.migrateTenant(TenancySql.tenant(slug, alias));
    }

    /** Rolls back every changeset of the tenant changelog in a schema, as the migrator does its work: as tenant_owner. */
    private void rollBackAll(String alias, String schema) throws Exception {
        try (Connection connection = TenancySql.connect(databases.get(alias), TenancySql.MIGRATOR_LOGIN,
                TenancySql.MIGRATOR_PASSWORD)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET ROLE tenant_owner");
                statement.execute("SET search_path TO " + schema + ", ref");
            }
            Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
            database.setDefaultSchemaName(schema);
            database.setLiquibaseSchemaName(schema);
            Liquibase liquibase = new Liquibase(TenancySql.TEST_TENANT_CHANGELOG, new ClassLoaderResourceAccessor(), database);
            liquibase.rollback((int) applied(alias, schema), new Contexts(), new LabelExpression());
        }
    }

    // --- the tests -------------------------------------------------------------------------------

    @Test
    @DisplayName("the tenant changelog applies to two tenant schemas, each table granted to its own tenant's roles only")
    void appliesToTwoTenantSchemas() throws SQLException {
        migrator.migrateShared(FIRST);

        MigrationResult alpha = migrate("alpha", FIRST);
        MigrationResult beta = migrate("beta", FIRST);

        assertThat(alpha.status()).isEqualTo(MigrationResult.Status.SUCCEEDED);
        assertThat(beta.status()).isEqualTo(MigrationResult.Status.SUCCEEDED);
        assertThat(alpha.changesets()).isPositive().isEqualTo((int) applied(FIRST, "t_alpha"));
        assertThat(alpha.database()).isEqualTo(FIRST);
        assertThat(alpha.error()).isNull();
        assertThat(tables(FIRST, "t_alpha")).contains("migrate_probe", "databasechangelog", "databasechangeloglock");
        assertThat(tables(FIRST, "t_beta")).contains("migrate_probe", "databasechangelog", "databasechangeloglock");
        // The table is granted to alpha's roles by the schema's default privileges, never to beta's.
        assertThat(strings(FIRST, "SELECT has_table_privilege('" + TenantNames.role("alpha", CONTEXT, false)
                + "', 't_alpha.migrate_probe', 'INSERT')::text")).containsExactly("true");
        assertThat(strings(FIRST, "SELECT has_table_privilege('" + TenantNames.role("beta", CONTEXT, false)
                + "', 't_alpha.migrate_probe', 'SELECT')::text")).containsExactly("false");
    }

    @Test
    @DisplayName("a second run applies nothing: changesets=0, the changelog unchanged")
    void secondRunIsANoOp() throws SQLException {
        migrator.migrateShared(FIRST);
        migrate("alpha", FIRST);
        long before = applied(FIRST, "t_alpha");

        MigrationResult again = migrate("alpha", FIRST);

        assertThat(before).as("changesets applied by the first run").isPositive();
        assertThat(again.status()).isEqualTo(MigrationResult.Status.SUCCEEDED);
        assertThat(again.changesets()).isZero();
        assertThat(applied(FIRST, "t_alpha")).isEqualTo(before);
        assertThat(migrator.migrateShared(FIRST)).as("ref/ and platform/ a second time").isZero();
    }

    @Test
    @DisplayName("every tenant changeset rolls back (P13): after a full rollback the schema holds only Liquibase's tables,"
            + " and the changelog applies again")
    void everyTenantChangesetRollsBack() throws Exception {
        migrator.migrateShared(FIRST);
        migrate("alpha", FIRST);
        long applied = applied(FIRST, "t_alpha");

        rollBackAll(FIRST, "t_alpha");

        assertThat(applied(FIRST, "t_alpha")).isZero();
        assertThat(tables(FIRST, "t_alpha")).containsExactly("databasechangelog", "databasechangeloglock");

        MigrationResult again = migrate("alpha", FIRST);

        assertThat(again.status()).isEqualTo(MigrationResult.Status.SUCCEEDED);
        assertThat(again.changesets()).isEqualTo((int) applied);
        assertThat(applied(FIRST, "t_alpha")).isEqualTo(applied);
    }

    @Test
    @DisplayName("ref/ and platform/ apply once per database, in their own schemas, and no tenant schema holds them")
    void platformAndRefAppliedOncePerDatabase() throws SQLException {
        int first = migrator.migrateShared(FIRST);
        int second = migrator.migrateShared(SECOND);
        migrate("alpha", FIRST);
        migrate("beta", FIRST);
        migrate("delta", SECOND);

        assertThat(first).isEqualTo(second).isPositive();
        // A service that publishes to analytics (P52) has the CDC heartbeat in platform, with row-level security.
        boolean analytics = getClass().getClassLoader()
                .getResource("db/changelog/platform/create-cdc-heartbeat-table.sql") != null;
        List<String> platformTables = new ArrayList<>(List.of("databasechangelog", "databasechangeloglock",
                "idempotency_key", "outbox_event"));
        List<String> platformFiles = new ArrayList<>(List.of("db/changelog/platform/create-outbox-event-table.sql",
                "db/changelog/platform/create-idempotency-key-table.sql"));
        List<String> secured = new ArrayList<>(List.of("idempotency_key", "outbox_event"));
        List<String> policies = new ArrayList<>(List.of("idempotency_key:service_jobs", "idempotency_key:tenant_rows",
                "outbox_event:service_jobs", "outbox_event:tenant_rows"));
        if (analytics) {
            platformTables.add("cdc_heartbeat");
            platformFiles.addAll(List.of("db/changelog/platform/create-cdc-heartbeat-table.sql",
                    "db/changelog/platform/enable-cdc-heartbeat-row-level-security.sql"));
            secured.add("cdc_heartbeat");
            policies.add("cdc_heartbeat:cdc_heartbeat_tenant");
        }
        platformTables.sort(null);
        secured.sort(null);
        policies.sort(null);
        for (String alias : List.of(FIRST, SECOND)) {
            assertThat(tables(alias, "platform")).as(alias).containsExactlyElementsOf(platformTables);
            assertThat(strings(alias, "SELECT filename FROM platform.databasechangelog ORDER BY orderexecuted")).as(alias)
                    .containsExactlyElementsOf(platformFiles);
            // The service's own ref tables may be there (the ref template's), but none of platform's.
            assertThat(tables(alias, "ref")).as(alias).contains("databasechangelog", "databasechangeloglock")
                    .doesNotContain("outbox_event", "idempotency_key");
            // Row-level security on the platform tables, with R9's two policies (the heartbeat's one tenant policy).
            assertThat(strings(alias, "SELECT relname FROM pg_class WHERE relnamespace = 'platform'::regnamespace"
                    + " AND relrowsecurity ORDER BY relname")).as(alias).containsExactlyElementsOf(secured);
            assertThat(strings(alias, "SELECT tablename || ':' || policyname FROM pg_policies WHERE schemaname = 'platform'"
                    + " ORDER BY 1")).as(alias).containsExactlyElementsOf(policies);
            // Liquibase's own tables in ref are no tenant's to read, nor the import jobs' to write.
            assertThat(strings(alias, "SELECT has_table_privilege('ref_reader', 'ref.databasechangelog', 'SELECT')::text"
                    + " || has_table_privilege('ref_writer', 'ref.databasechangelog', 'INSERT')::text"))
                    .as(alias).containsExactly("falsefalse");
        }
        for (String schema : List.of("t_alpha", "t_beta")) {
            assertThat(tables(FIRST, schema)).as(schema).doesNotContain("outbox_event", "idempotency_key");
        }
        assertThat(tables(SECOND, "t_delta")).doesNotContain("outbox_event", "idempotency_key");
    }
}
