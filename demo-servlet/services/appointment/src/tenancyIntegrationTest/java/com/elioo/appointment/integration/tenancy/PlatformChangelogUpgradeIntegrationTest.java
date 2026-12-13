package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import com.elioo.appointment.core.migrate.ChangelogRunner;

/**
 * A database whose platform tables were migrated before F18 starts on today's platform changelog (F95, GUIDE §10). F18
 * quoted the app login in the two platform changesets after databases had applied them, so each carries
 * {@code --validCheckSum: ANY}: the kit renders the date and the service's name into the text, so the earlier
 * checksum differs per service. This test applies the platform changelog as it was then ({@code platform-before-f18/},
 * the old text under the kit's own paths) to a fresh database, then migrates it the way a deploy does
 * ({@code migrateShared}): without the {@code ANY} that run fails on the checksums.
 */
@DisplayName("Platform changelog upgrade")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
class PlatformChangelogUpgradeIntegrationTest {

    private static final String OLD_PLATFORM_CHANGELOG = "platform-before-f18/db.changelog-platform.yaml";
    private static final String PLATFORM = "platform";
    private static final String EDITED = " WHERE (id LIKE '%-create-platform-outbox-event-table'"
            + " OR id LIKE '%-create-platform-idempotency-key-table')";

    @Test
    @DisplayName("the two changesets F18 edited are accepted with their old checksums and not run again")
    void databaseMigratedBeforeF18Upgrades() throws Exception {
        String database = TenancySql.freshDatabase("platform_upgrade");
        try (Connection migrator = TenancySql.connect(database, TenancySql.MIGRATOR_LOGIN, TenancySql.MIGRATOR_PASSWORD)) {
            assertThat(ChangelogRunner.update(migrator, OLD_PLATFORM_CHANGELOG, PLATFORM, PLATFORM, Duration.ofMinutes(1)))
                    .isEqualTo(2);
        }

        TenancySql.migrator(Map.of(TenancySql.SHARED_ALIAS, database)).migrateShared(TenancySql.SHARED_ALIAS);

        // A layer may append its own platform changesets (the CDC heartbeat); the two edited ones keep their first rows.
        assertThat(count(database, "SELECT count(*) FROM platform.databasechangelog" + EDITED))
                .as("one row each for the two edited changesets").isEqualTo(2);
        assertThat(count(database, "SELECT count(*) FROM platform.databasechangelog" + EDITED
                + " AND orderexecuted <= 2 AND exectype = 'EXECUTED'"))
                .as("the edited changesets are not run again: their rows are the first run's").isEqualTo(2);
        assertThat(count(database, "SELECT count(*) FROM pg_policies WHERE schemaname = 'platform'"
                + " AND policyname = 'service_jobs'")).isEqualTo(2);
    }

    private static long count(String database, String sql) throws SQLException {
        try (Connection superuser = TenancySql.superuser(database); Statement statement = superuser.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        }
    }
}
