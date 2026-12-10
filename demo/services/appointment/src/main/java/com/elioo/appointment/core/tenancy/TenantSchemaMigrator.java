package com.elioo.appointment.core.tenancy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.Objects;

import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.elioo.appointment.core.migrate.ChangelogRunner;
import com.elioo.appointment.core.migrate.MigrateProperties;
import com.elioo.appointment.core.migrate.MigrationStep;
import com.elioo.appointment.core.migrate.MigrationSteps;

/**
 * Applies the split changelogs of a service with tenancy (P51, GUIDE §10), as the migrator
 * ({@code elioo.migrate.username}, {@code migrator_<service>}), over each database alias's JDBC URL:
 * <ul>
 *   <li>{@link #migrateShared}: once per database, {@code ref/} in the {@code ref} schema, then {@code platform/} in the
 *       {@code platform} schema, each with Liquibase's own tables beside it, then every {@link MigrationStep}'s
 *       {@code afterDatabase} on the same connection (R19);</li>
 *   <li>{@link #migrateTenant}: once per tenant schema, {@code tenant/} as {@code tenant_owner}, so every table the schema
 *       holds is the owner's and the schema's default privileges grant it to the tenant's roles; Liquibase's own tables
 *       there are then taken from those roles again. The steps' {@code afterTenantSchema} follows, as the migrator.</li>
 * </ul>
 * Schemas and roles are built from the slug through {@link TenantNames}, never from text the record holds, so nothing
 * else reaches the SQL.
 */
public final class TenantSchemaMigrator {

    /** The tenant changelog: every tenant schema (P51). */
    public static final String TENANT_CHANGELOG = "db/changelog/tenant/db.changelog-tenant.yaml";
    /** The ref changelog: reference data, once per database. */
    public static final String REF_CHANGELOG = "db/changelog/ref/db.changelog-ref.yaml";
    /** The platform changelog: the kit's own tables, once per database. */
    public static final String PLATFORM_CHANGELOG = "db/changelog/platform/db.changelog-platform.yaml";

    private static final String REF = "ref";
    private static final String PLATFORM = "platform";

    private final TenancyProperties tenancy;
    private final MigrateProperties migrate;
    private final String service;
    private final Clock clock;
    private final MigrationSteps steps;
    private final String tenantChangelog;

    /**
     * A migrator with no {@link MigrationStep}, over the service's tenant changelog.
     *
     * @param service the service ({@code spring.application.name}), in each result
     * @param clock   when each result ended (D2: time comes from the injected clock)
     */
    public TenantSchemaMigrator(TenancyProperties tenancy, MigrateProperties migrate, String service, Clock clock) {
        this(tenancy, migrate, service, clock,
                new MigrationSteps(new DefaultListableBeanFactory().getBeanProvider(MigrationStep.class)), TENANT_CHANGELOG);
    }

    /**
     * @param steps           the service's {@link MigrationStep}s, run after each database and each tenant schema
     * @param tenantChangelog the tenant changelog, a classpath resource: {@link #TENANT_CHANGELOG} in a service
     */
    public TenantSchemaMigrator(TenancyProperties tenancy, MigrateProperties migrate, String service, Clock clock,
            MigrationSteps steps, String tenantChangelog) {
        this.tenancy = Objects.requireNonNull(tenancy, "tenancy");
        this.migrate = Objects.requireNonNull(migrate, "migrate");
        this.service = Objects.requireNonNull(service, "service");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.steps = Objects.requireNonNull(steps, "steps");
        this.tenantChangelog = Objects.requireNonNull(tenantChangelog, "tenantChangelog");
    }

    /** A database whose shared changelogs or steps failed; the cause names the failure. */
    public static final class DatabaseMigrationException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        DatabaseMigrationException(Throwable cause) {
            super("The database could not be migrated", cause);
        }
    }

    /**
     * Applies {@code ref/}, then {@code platform/}, to the database {@code alias} names, then runs the steps'
     * {@code afterDatabase}. Liquibase's tables in {@code ref} are taken from {@code ref_reader} and {@code ref_writer},
     * whom the schema's default privileges would give them.
     *
     * @return how many changesets this run applied
     * @throws DatabaseMigrationException a changelog or a step failed
     */
    public int migrateShared(String alias) {
        int changesets;
        // A connection per changelog: Liquibase keeps its record of a changelog table per connection, so a second
        // changelog on the same connection would be recorded in the first one's schema.
        try (Connection migrator = connect(alias); Statement statement = migrator.createStatement()) {
            changesets = ChangelogRunner.update(migrator, REF_CHANGELOG, REF, REF, migrate.lockWait());
            statement.execute("REVOKE ALL ON ref.databasechangelog, ref.databasechangeloglock FROM ref_reader, ref_writer");
        } catch (SQLException | RuntimeException e) {
            throw new DatabaseMigrationException(e);
        }
        try (Connection migrator = connect(alias)) {
            changesets += ChangelogRunner.update(migrator, PLATFORM_CHANGELOG, PLATFORM, PLATFORM, migrate.lockWait());
            steps.afterDatabase(migrator, alias);
            return changesets;
        } catch (SQLException | RuntimeException e) {
            throw new DatabaseMigrationException(e);
        }
    }

    /**
     * On one connection: {@code SET ROLE tenant_owner; SET search_path TO <schema>, ref}; the tenant changelog with
     * Liquibase's tables in {@code <schema>}; then {@code REVOKE ALL ON databasechangelog, databasechangeloglock FROM
     * <rw>, <ro>}; {@code RESET ROLE}; the steps' {@code afterTenantSchema}. Never throws: a failure is a
     * {@link MigrationResult.Status#FAILED} result named by the error's class.
     */
    public MigrationResult migrateTenant(TenantRecord tenant) {
        long start = System.nanoTime();
        String context = tenancy.context();
        TenantRecord.Placement placement = tenant.placementFor(context).orElse(null);
        String alias = placement == null ? null : placement.database();
        int changesets = 0;
        try {
            if (placement == null) {
                throw new IllegalStateException("The tenant has no placement for this context");
            }
            String schema = TenantNames.schema(tenant.id());
            if (!schema.equals(placement.schema())) {
                throw new IllegalStateException("The placement's schema is not the tenant's");
            }
            try (Connection migrator = connect(alias); Statement statement = migrator.createStatement()) {
                statement.execute("SET ROLE tenant_owner");
                statement.execute("SET search_path TO " + schema + ", ref");
                changesets = ChangelogRunner.update(migrator, tenantChangelog, schema, schema, migrate.lockWait());
                statement.execute("REVOKE ALL ON " + schema + ".databasechangelog, " + schema + ".databasechangeloglock FROM "
                        + TenantNames.role(tenant.id(), context, false) + ", " + TenantNames.role(tenant.id(), context, true));
                statement.execute("RESET ROLE");
                steps.afterTenantSchema(migrator, tenant.id(), schema);
            }
            return result(tenant, alias, MigrationResult.Status.SUCCEEDED, null, changesets, start);
        } catch (SQLException | RuntimeException e) {
            return result(tenant, alias, MigrationResult.Status.FAILED, errorOf(e), changesets, start);
        }
    }

    /** A tenant not migrated because its database failed first: the database's error. */
    MigrationResult notMigrated(TenantRecord tenant, String alias, String error) {
        return result(tenant, alias, MigrationResult.Status.FAILED, error, 0, System.nanoTime());
    }

    /** What a log line or an event may say about a failure: the class of the error under the kit's own wrappers. */
    static String errorOf(Throwable e) {
        Throwable named = e instanceof DatabaseMigrationException && e.getCause() != null ? e.getCause() : e;
        return ChangelogRunner.errorOf(named);
    }

    private MigrationResult result(TenantRecord tenant, String alias, MigrationResult.Status status, String error,
            int changesets, long startNanos) {
        return new MigrationResult(tenant.id(), service, tenancy.context(), status, error, clock.instant(), alias, changesets,
                (System.nanoTime() - startNanos) / 1_000_000);
    }

    private Connection connect(String alias) throws SQLException {
        TenantDatabase database = tenancy.databases().get(alias);
        if (database == null) {
            throw new IllegalStateException("The database alias is not configured");
        }
        return DriverManager.getConnection(database.jdbcUrl(), migrate.username(), migrate.password());
    }
}
