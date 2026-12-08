package {{root}}.integration.tenancy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import {{root}}.core.tenancy.TenantNames;
import {{root}}.integration.AbstractIntegrationTest;

/**
 * Runs the tenancy reference SQL on the shared test container (P51). {@link #bootstrap} runs
 * {@code db/tenancy/bootstrap.sql}, what a DBA runs once per database; {@link #provision} runs
 * {@code tenancy/provision-tenant.sql}, what the registry runs for a new tenant, with the same four variables
 * substituted. {@link #createDatabase} makes a database once, however often it is asked: a test class takes its
 * own database and a second run of the class finds it there.
 */
public final class TenancySql {

    private static final String BOOTSTRAP = "db/tenancy/bootstrap.sql";
    private static final String PROVISION = "tenancy/provision-tenant.sql";

    /** The two databases the kit's tests place tenants in: the container's own is {@code shared-1}. */
    public static final String SHARED_ALIAS = "shared-1";
    public static final String OWN_ALIAS = "own-1";
    public static final String OWN_DATABASE = "own_test";
    /** The service's context and login in the test databases. */
    public static final String CONTEXT = "{{schema}}";
    public static final String SERVICE = "{{service}}";
    public static final String APP_LOGIN = "app_{{service}}";
    /** Logins are cluster-wide: the same password as {@code DatabaseRolesIntegrationTest} sets, so neither undoes the other. */
    public static final String APP_PASSWORD = "secret";

    /** Which tenants each test database holds: {@code alpha}, {@code beta}, {@code north-clinic}, and {@code delta} on its own. */
    private static final Map<String, List<String>> TENANTS = Map.of(
            SHARED_ALIAS, List.of("alpha", "beta", "north-clinic"),
            OWN_ALIAS, List.of("delta"));

    private TenancySql() {
    }

    /** Creates the database when it is missing and returns its name; the container's superuser owns it. */
    public static String createDatabase(String name) throws SQLException {
        if (!name.matches("[a-z][a-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("A test database is [a-z][a-z0-9_]{0,62}");
        }
        try (Connection admin = connect(null, AbstractIntegrationTest.POSTGRES.getUsername(),
                AbstractIntegrationTest.POSTGRES.getPassword())) {
            try (PreparedStatement exists = admin.prepareStatement("SELECT 1 FROM pg_database WHERE datname = ?")) {
                exists.setString(1, name);
                try (ResultSet found = exists.executeQuery()) {
                    if (found.next()) {
                        return name;
                    }
                }
            }
            try (Statement statement = admin.createStatement()) {
                statement.execute("CREATE DATABASE " + name);
            }
        }
        return name;
    }

    /** The database an alias names in the tests: the container's own for {@code shared-1}, {@code own_test} for {@code own-1}. */
    public static String databaseOf(String alias) {
        return SHARED_ALIAS.equals(alias) ? AbstractIntegrationTest.POSTGRES.getDatabaseName() : OWN_DATABASE;
    }

    /** The JDBC URL of a database on the container. */
    public static String jdbcUrl(String database) {
        return "jdbc:postgresql://" + AbstractIntegrationTest.POSTGRES.getHost() + ":"
                + AbstractIntegrationTest.POSTGRES.getMappedPort(5432) + "/" + database;
    }

    /**
     * Makes the two test databases ready for the tenancy tests, however often and from whichever class it is asked
     * (idempotent, shared: the tenancy test bases and the layer's {@code TestTenancy} call it). Each database is
     * bootstrapped; {@code alpha}, {@code beta} and {@code north-clinic} are provisioned in {@code shared-1} and
     * {@code delta} in {@code own-1}; each tenant schema gets {@code tenant_probe(id uuid, label text)}, created as
     * {@code tenant_owner}; the app login gets its password and the right to use the service's own schema in
     * {@code shared-1} (where the kit's own tables still live until they move to {@code platform}).
     */
    public static synchronized void prepareTestTenants() throws SQLException {
        createDatabase(OWN_DATABASE);
        for (Map.Entry<String, List<String>> entry : TENANTS.entrySet()) {
            try (Connection superuser = superuser(databaseOf(entry.getKey())); Statement statement = superuser.createStatement()) {
                bootstrap(superuser);
                statement.execute("ALTER ROLE " + APP_LOGIN + " PASSWORD '" + APP_PASSWORD + "'");
                for (String slug : entry.getValue()) {
                    provision(superuser, slug, CONTEXT, SERVICE);
                    statement.execute("SET ROLE tenant_owner");
                    statement.execute("CREATE TABLE IF NOT EXISTS " + TenantNames.schema(slug)
                            + ".tenant_probe (id uuid PRIMARY KEY, label text)");
                    statement.execute("RESET ROLE");
                }
                if (SHARED_ALIAS.equals(entry.getKey())) {
                    String owner = AbstractIntegrationTest.POSTGRES.getUsername();
                    statement.execute("CREATE SCHEMA IF NOT EXISTS " + CONTEXT);
                    statement.execute("GRANT USAGE ON SCHEMA " + CONTEXT + " TO " + APP_LOGIN);
                    statement.execute("GRANT ALL ON ALL TABLES IN SCHEMA " + CONTEXT + " TO " + APP_LOGIN);
                    statement.execute("GRANT ALL ON ALL SEQUENCES IN SCHEMA " + CONTEXT + " TO " + APP_LOGIN);
                    statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE " + owner + " IN SCHEMA " + CONTEXT
                            + " GRANT ALL ON TABLES TO " + APP_LOGIN);
                    statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE " + owner + " IN SCHEMA " + CONTEXT
                            + " GRANT ALL ON SEQUENCES TO " + APP_LOGIN);
                }
            }
        }
    }

    /** Empties {@code tenant_probe} of every test tenant. */
    public static synchronized void emptyProbeTables() throws SQLException {
        for (Map.Entry<String, List<String>> entry : TENANTS.entrySet()) {
            try (Connection superuser = superuser(databaseOf(entry.getKey())); Statement statement = superuser.createStatement()) {
                for (String slug : entry.getValue()) {
                    statement.execute("TRUNCATE " + TenantNames.schema(slug) + ".tenant_probe");
                }
            }
        }
    }

    /** The container's superuser, connected to {@code database} ({@code null}: the container's own database). */
    public static Connection superuser(String database) throws SQLException {
        return connect(database, AbstractIntegrationTest.POSTGRES.getUsername(),
                AbstractIntegrationTest.POSTGRES.getPassword());
    }

    /** A login on the container; {@code database} is {@code null} for the container's own database. */
    public static Connection connect(String database, String user, String password) throws SQLException {
        return DriverManager.getConnection(
                jdbcUrl(database == null ? AbstractIntegrationTest.POSTGRES.getDatabaseName() : database), user, password);
    }

    /** Runs the bootstrap in the connection's database; it is idempotent. */
    public static void bootstrap(Connection superuser) throws SQLException {
        run(superuser, read(BOOTSTRAP));
    }

    /** Provisions one tenant for one service context in the connection's database; it is idempotent. */
    public static void provision(Connection superuser, String slug, String context, String service)
            throws SQLException {
        TenantNames.role(slug, context, false);   // refuses a slug or context outside the contract's forms
        if (!service.matches("[a-z][a-z0-9_]{0,40}")) {
            throw new IllegalArgumentException("A service is [a-z][a-z0-9_]{0,40}");
        }
        String sql = read(PROVISION)
                .replace("${slug}", slug)
                .replace("${schema}", TenantNames.schema(slug))
                .replace("${context}", context)
                .replace("${service}", service);
        run(superuser, sql);
    }

    private static void run(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String read(String resource) {
        try (InputStream in = TenancySql.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Not on the classpath: " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
