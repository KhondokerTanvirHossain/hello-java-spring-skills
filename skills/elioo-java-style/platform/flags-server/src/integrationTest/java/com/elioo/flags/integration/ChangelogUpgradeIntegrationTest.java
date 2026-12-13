package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import liquibase.ChecksumVersion;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.changelog.ChangeSet;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * A database migrated before F81 starts on today's changelog (F95, GUIDE §10). F81 quoted the runtime user in two
 * changesets that were already applied, which changes their checksums: without their {@code validCheckSum}, Liquibase
 * refuses such a database and the server never starts. The old changelog
 * ({@code src/integrationTest/resources/changelog-before-f81/}) is applied first, in a database of its own beside
 * the server's, as the owner; then the server's own changelog runs over it.
 */
@DisplayName("The changelog over a database migrated before F81")
class ChangelogUpgradeIntegrationTest {

    private static final String DATABASE = "flags_upgrade";
    private static final String OWNER = "flags_owner";
    /** The runtime user of the shared container ({@code docker/init-db.sql}): a name the old, unquoted text took. */
    private static final String RUNTIME = "flags_app";
    private static final String OLD_MASTER = "changelog-before-f81/db.changelog-master.yaml";
    private static final String MASTER = "db/changelog/db.changelog-master.yaml";

    private static String jdbcUrl() {
        return AbstractFlagsServerTest.POSTGRES.getJdbcUrl().replace("/flags?", "/" + DATABASE + "?")
                .replaceAll("/flags$", "/" + DATABASE);
    }

    private static Liquibase liquibase(String master, Connection connection) throws Exception {
        Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
        Liquibase liquibase = new Liquibase(master, new ClassLoaderResourceAccessor(), database);
        liquibase.setChangeLogParameter("runtimeUser", RUNTIME);
        return liquibase;
    }

    private static long scalar(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String storedChecksum(Connection connection, String id) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT md5sum FROM databasechangelog WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).as("changeset " + id + " applied").isTrue();
                return rs.getString(1);
            }
        }
    }

    private static boolean may(Connection connection, String table, String privilege) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT has_table_privilege(?, ?, ?)")) {
            statement.setString(1, RUNTIME);
            statement.setString(2, table);
            statement.setString(3, privilege);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    @Test
    @DisplayName("the two changesets F81 edited keep their old checksums and pass; the changesets since then apply")
    void databaseMigratedBeforeF81Upgrades() throws Exception {
        try (Connection owner = DriverManager.getConnection(AbstractFlagsServerTest.POSTGRES.getJdbcUrl(), OWNER, OWNER);
             Statement statement = owner.createStatement()) {
            // Re-runnable on a reused container.
            statement.executeUpdate("DROP DATABASE IF EXISTS " + DATABASE);
            statement.executeUpdate("CREATE DATABASE " + DATABASE + " OWNER " + OWNER);
        }
        // Liquibase closes its connection when it is closed: each run, and the reads between, take their own.
        try (Connection connection = DriverManager.getConnection(jdbcUrl(), OWNER, OWNER);
             Liquibase before = liquibase(OLD_MASTER, connection)) {
            before.update(new Contexts(), new LabelExpression());
        }
        String schemaBefore;
        String grantsBefore;
        try (Connection connection = DriverManager.getConnection(jdbcUrl(), OWNER, OWNER)) {
            assertThat(scalar(connection, "SELECT count(*) FROM databasechangelog")).isEqualTo(10);
            schemaBefore = storedChecksum(connection, "2026-12-04-create-schema");
            grantsBefore = storedChecksum(connection, "2026-12-04-grant-runtime-user");
        }

        try (Connection connection = DriverManager.getConnection(jdbcUrl(), OWNER, OWNER);
             Liquibase today = liquibase(MASTER, connection)) {
            // Not a vacuous pass: today's text has other checksums than the ones the database holds.
            for (ChangeSet changeSet : today.getDatabaseChangeLog().getChangeSets()) {
                String stored = switch (changeSet.getId()) {
                    case "2026-12-04-create-schema" -> schemaBefore;
                    case "2026-12-04-grant-runtime-user" -> grantsBefore;
                    default -> null;
                };
                if (stored != null) {
                    assertThat(changeSet.generateCheckSum(ChecksumVersion.V9).toString())
                            .as(changeSet.getId() + " was edited after it was applied").isNotEqualTo(stored);
                }
            }

            today.update(new Contexts(), new LabelExpression());

            assertThat(scalar(connection, "SELECT count(*) FROM databasechangelog")).isEqualTo(12);
            assertThat(scalar(connection, "SELECT count(*) FROM databasechangelog WHERE id IN"
                    + " ('2026-12-04-create-schema', '2026-12-04-grant-runtime-user')"
                    + " AND orderexecuted <= 10 AND exectype = 'EXECUTED'"))
                    .as("the edited changesets are not run again: their rows are the first run's").isEqualTo(2);
            assertThat(scalar(connection, "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'flags'"
                    + " AND table_name = 'console_user' AND column_name = 'credentials_version'")).isEqualTo(1);
            assertThat(may(connection, "flags.ff4j_features", "DELETE")).isTrue();
            assertThat(may(connection, "flags.flag_registration", "UPDATE")).isTrue();
            assertThat(may(connection, "flags.flag_registration", "DELETE")).as("revoked since F81").isFalse();
        }
    }
}
