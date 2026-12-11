package com.elioo.appointment.core.analytics;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

import com.elioo.appointment.core.migrate.MigrationStep;

import lombok.extern.slf4j.Slf4j;

/**
 * Keeps the analytics publication as part of a migrate run (P52, R4): after a database's changelogs it applies
 * {@link CdcPublication#applyDatabase}, and after each tenant schema's changelog, before that schema's result is
 * reported, {@link CdcPublication#applyTenantSchema}. A service with no allowlist publishes nothing.
 *
 * <p>The migrator must hold the privileges of {@code db/analytics/bootstrap-analytics.sql} (the DBA's addendum to plan 1's
 * bootstrap): without them the first {@code afterDatabase} fails and the database is reported failed.
 *
 * <p>With tenancy, the database alias equal to {@code elioo.tenancy.platform-database} is the service's {@code main}
 * database (heartbeat id {@code main}); every other alias is a tenant's own database (R8), whose heartbeat id is the
 * alias. {@code afterTenantSchema} is called concurrently; {@link CdcPublication} serialises itself.
 */
@Slf4j
public final class CdcMigrationStep implements MigrationStep {

    private final CdcPublication publication;
    private final CdcSettings settings;
    private final boolean tenancy;
    private final String platformDatabase;
    private final boolean allowlisted;

    /**
     * @param allowlist        the service's allowlist; empty when it has none
     * @param settings         {@code elioo.analytics.*}
     * @param tenancy          whether tables live in tenant schemas ({@code elioo.tenancy.enabled}, schema isolation)
     * @param platformDatabase the alias of the platform database, {@code elioo.tenancy.platform-database}
     */
    public CdcMigrationStep(Optional<Allowlist> allowlist, CdcSettings settings, boolean tenancy,
            String platformDatabase) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.tenancy = tenancy;
        this.platformDatabase = platformDatabase;
        this.allowlisted = allowlist.isPresent();
        this.publication = allowlist.map(list -> new CdcPublication(list, settings, tenancy)).orElse(null);
    }

    @Override
    public void afterDatabase(Connection migrator, String databaseAlias) throws SQLException {
        if (!allowlisted) {
            log.info("no analytics allowlist: nothing published");
            return;
        }
        publication.applyDatabase(migrator, heartbeatId(databaseAlias));
    }

    @Override
    public void afterTenantSchema(Connection migrator, String tenantId, String schema) throws SQLException {
        if (allowlisted) {
            publication.applyTenantSchema(migrator, tenantId, schema);
        }
    }

    private String heartbeatId(String databaseAlias) {
        if (!tenancy) {
            return settings.databaseAlias();
        }
        return databaseAlias.equals(platformDatabase) ? MAIN : databaseAlias;
    }
}
