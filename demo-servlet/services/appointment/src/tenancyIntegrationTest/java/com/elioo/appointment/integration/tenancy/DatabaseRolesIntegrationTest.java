package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The database side of tenancy (P51): the bootstrap a DBA runs once and the SQL that provisions a tenant. Plain
 * JDBC on the shared container, in a database of its own. The kit's two stacks run the same test.
 */
@DisplayName("Database roles and schemas")
class DatabaseRolesIntegrationTest {

    private static final String SERVICE = "appointment";
    private static final String CONTEXT = TenancySql.CONTEXT;
    private static final String APP = "app_" + SERVICE;
    private static final String MIGRATOR = "migrator_" + SERVICE;
    private static final String PASSWORD = "secret";
    private static final String ALPHA_RW = "t_alpha__" + CONTEXT + "_rw";
    private static final String ALPHA_RO = "t_alpha__" + CONTEXT + "_ro";
    private static final String DATABASE = "tenancy_roles_test";
    /** The analytics layer's DBA addendum (P52), on the classpath only when the service has that layer too. */
    private static final String ANALYTICS_ADDENDUM = "db/analytics/bootstrap-analytics.sql";
    /** The platform changelog's files (P51, R9): plain SQL naming the app login, quoted, in its policies and grants. */
    private static final List<String> PLATFORM_CHANGELOGS = List.of(
            "db/changelog/platform/create-outbox-event-table.sql",
            "db/changelog/platform/create-idempotency-key-table.sql");

    @BeforeAll
    static void prepare() throws SQLException {
        TenancySql.createDatabase(DATABASE);
        try (Connection superuser = TenancySql.superuser(DATABASE); Statement statement = superuser.createStatement()) {
            TenancySql.bootstrap(superuser);
            TenancySql.provision(superuser, "alpha", CONTEXT, SERVICE);
            TenancySql.provision(superuser, "beta", CONTEXT, SERVICE);
            // Passwords are set out of band; the test sets its own.
            statement.execute("ALTER ROLE " + TenancySql.quote(APP) + " PASSWORD '" + PASSWORD + "'");
            statement.execute("SET ROLE tenant_owner");
            statement.execute("CREATE TABLE t_alpha.vital_sign (id int PRIMARY KEY, reading text)");
            statement.execute("CREATE TABLE t_beta.vital_sign (id int PRIMARY KEY, reading text)");
            statement.execute("RESET ROLE");
            statement.execute("SET ROLE " + TenancySql.quote(MIGRATOR));
            statement.execute("CREATE TABLE ref.code (id int PRIMARY KEY, label text)");
            statement.execute("RESET ROLE");
        }
    }

    private static Connection app() throws SQLException {
        return TenancySql.connect(DATABASE, APP, PASSWORD);
    }

    /** The SQLState the statement fails with; the statement must fail. */
    private static String sqlState(Connection connection, String sql) {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            return e.getSQLState();
        }
        throw new AssertionError("Expected a failure: " + sql);
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Test
    @DisplayName("the app login starts in no_tenant, where there is nothing to read")
    void appLoginDefaultsToNoTenant() throws SQLException {
        try (Connection app = app(); Statement statement = app.createStatement();
                ResultSet path = statement.executeQuery("SHOW search_path")) {
            assertThat(path.next()).isTrue();
            assertThat(path.getString(1)).isEqualTo("no_tenant");
            assertThat(sqlState(app, "SELECT * FROM vital_sign")).isEqualTo("42P01");
        }
    }

    @Test
    @DisplayName("both tenant roles are granted to the app login to switch to, not to inherit")
    void grantsAreSetOnlyNotInherited() throws SQLException {
        try (Connection superuser = TenancySql.superuser(DATABASE); Statement statement = superuser.createStatement();
                ResultSet grants = statement.executeQuery("""
                        SELECT r.rolname, m.inherit_option, m.set_option
                          FROM pg_auth_members m
                          JOIN pg_roles r ON r.oid = m.roleid
                          JOIN pg_roles member ON member.oid = m.member
                         WHERE member.rolname = '%s' AND r.rolname IN ('%s', '%s')
                         ORDER BY r.rolname""".formatted(APP, ALPHA_RW, ALPHA_RO))) {
            int rows = 0;
            while (grants.next()) {
                rows++;
                assertThat(grants.getBoolean("inherit_option")).as(grants.getString("rolname")).isFalse();
                assertThat(grants.getBoolean("set_option")).as(grants.getString("rolname")).isTrue();
            }
            assertThat(rows).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("the app login cannot read a tenant table until it switches role")
    void appLoginCannotReadATenantTableWithoutSetRole() throws SQLException {
        try (Connection app = app()) {
            assertThat(sqlState(app, "SELECT * FROM t_alpha.vital_sign")).isEqualTo("42501");
        }
    }

    @Test
    @DisplayName("a tenant's role cannot reach another tenant's schema")
    void schemaQualifiedQueryToOtherTenantIsDenied() throws SQLException {
        try (Connection app = app()) {
            execute(app, "SET ROLE " + ALPHA_RW);
            execute(app, "SELECT * FROM t_alpha.vital_sign");
            assertThat(sqlState(app, "SELECT * FROM t_beta.vital_sign")).isEqualTo("42501");
        }
    }

    @Test
    @DisplayName("ref is readable by a tenant's role and writable by ref_writer only")
    void refTableReadableNotWritable() throws SQLException {
        try (Connection app = app()) {
            execute(app, "SET ROLE " + ALPHA_RW);
            execute(app, "SELECT * FROM ref.code");
            assertThat(sqlState(app, "INSERT INTO ref.code VALUES (9, 'x')")).isEqualTo("42501");
        }
        try (Connection superuser = TenancySql.superuser(DATABASE)) {
            execute(superuser, "SET ROLE ref_writer");
            assertThatCode(() -> execute(superuser, "INSERT INTO ref.code VALUES (1, 'one')")).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("a table the owner creates later is readable by _ro and writable by _rw with no grant")
    void newTableNeedsNoGrant() throws SQLException {
        try (Connection superuser = TenancySql.superuser(DATABASE)) {
            execute(superuser, "SET ROLE tenant_owner");
            execute(superuser, "CREATE TABLE t_alpha.later (id int PRIMARY KEY)");
            execute(superuser, "RESET ROLE");
        }
        try (Connection app = app()) {
            execute(app, "SET ROLE " + ALPHA_RO);
            execute(app, "SELECT * FROM t_alpha.later");
            assertThat(sqlState(app, "INSERT INTO t_alpha.later VALUES (1)")).isEqualTo("42501");
            execute(app, "RESET ROLE");
            execute(app, "SET ROLE " + ALPHA_RW);
            assertThatCode(() -> execute(app, "INSERT INTO t_alpha.later VALUES (2)")).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("a service whose name holds a '-' gets its logins: bootstrap, provision, the platform tables, "
            + "connect, switch role")
    void hyphenatedServiceProvisions() throws SQLException {
        String service = "health-record";
        String context = "health_record";
        String appLogin = "app_" + service;
        String migratorLogin = "migrator_" + service;
        String database = TenancySql.createDatabase("tenancy_hyphen_test");
        try {
            boolean analytics = TenancySql.class.getClassLoader().getResource(ANALYTICS_ADDENDUM) != null;
            try (Connection superuser = TenancySql.superuser(database); Statement statement = superuser.createStatement()) {
                TenancySql.bootstrap(superuser, service);
                if (analytics) {
                    statement.execute(TenancySql.script(ANALYTICS_ADDENDUM, service));
                }
                TenancySql.provision(superuser, "alpha", context, service);
                statement.execute("ALTER ROLE " + TenancySql.quote(appLogin) + " PASSWORD '" + PASSWORD + "'");
                // The migrator applies the platform changelog as itself (it owns the platform schema), rendered for
                // this name.
                statement.execute("SET ROLE " + TenancySql.quote(migratorLogin));
                for (String changelog : PLATFORM_CHANGELOGS) {
                    statement.execute(TenancySql.script(changelog, service));
                }
                statement.execute("RESET ROLE");
            }
            try (Connection app = TenancySql.connect(database, appLogin, PASSWORD); Statement statement = app.createStatement()) {
                for (String table : List.of("platform.outbox_event", "platform.idempotency_key")) {
                    try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM " + table)) {
                        assertThat(rows.next()).as("the app login reads " + table + " (its grant and policy)").isTrue();
                    }
                }
                try (ResultSet path = statement.executeQuery("SHOW search_path")) {
                    assertThat(path.next()).isTrue();
                    assertThat(path.getString(1)).isEqualTo("no_tenant");
                }
                statement.execute("SET ROLE t_alpha__" + context + "_rw");
                try (ResultSet role = statement.executeQuery("SELECT current_user")) {
                    assertThat(role.next()).isTrue();
                    assertThat(role.getString(1)).isEqualTo("t_alpha__" + context + "_rw");
                }
            }
            if (analytics) {
                try (Connection superuser = TenancySql.superuser(database); Statement statement = superuser.createStatement();
                        ResultSet migrator = statement.executeQuery("""
                                SELECT rolcreaterole, rolreplication, has_database_privilege(rolname, current_database(), 'CREATE')
                                  FROM pg_roles WHERE rolname = '%s'""".formatted(migratorLogin))) {
                    assertThat(migrator.next()).isTrue();
                    assertThat(migrator.getBoolean(1)).as("CREATEROLE").isTrue();
                    assertThat(migrator.getBoolean(2)).as("REPLICATION").isTrue();
                    assertThat(migrator.getBoolean(3)).as("CREATE on the database").isTrue();
                }
            }
        } finally {
            dropLogins(database, appLogin, migratorLogin);
        }
    }

    /**
     * Logins are cluster-wide, so the test's own leave with it, whatever its outcome: what they own or were granted in
     * its database first ({@code DROP OWNED BY}), then the logins themselves.
     */
    private static void dropLogins(String database, String... logins) throws SQLException {
        try (Connection superuser = TenancySql.superuser(database); Statement statement = superuser.createStatement()) {
            for (String login : logins) {
                try (ResultSet exists = statement.executeQuery("SELECT 1 FROM pg_roles WHERE rolname = '" + login + "'")) {
                    if (!exists.next()) {
                        continue;
                    }
                }
                statement.execute("DROP OWNED BY " + TenancySql.quote(login));
            }
        }
        try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
            for (String login : logins) {
                statement.execute("DROP ROLE IF EXISTS " + TenancySql.quote(login));
            }
        }
    }

    @Test
    @DisplayName("running the bootstrap and a provision again makes no error")
    void bootstrapIsIdempotent() throws SQLException {
        try (Connection superuser = TenancySql.superuser(DATABASE)) {
            assertThatCode(() -> {
                TenancySql.bootstrap(superuser);
                TenancySql.provision(superuser, "alpha", CONTEXT, SERVICE);
            }).doesNotThrowAnyException();
        }
    }
}
