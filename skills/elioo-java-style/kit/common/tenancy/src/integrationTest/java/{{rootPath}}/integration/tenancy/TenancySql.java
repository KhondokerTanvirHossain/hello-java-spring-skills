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

    /** The container's superuser, connected to {@code database} ({@code null}: the container's own database). */
    public static Connection superuser(String database) throws SQLException {
        return connect(database, AbstractIntegrationTest.POSTGRES.getUsername(),
                AbstractIntegrationTest.POSTGRES.getPassword());
    }

    /** A login on the container; {@code database} is {@code null} for the container's own database. */
    public static Connection connect(String database, String user, String password) throws SQLException {
        String url = "jdbc:postgresql://" + AbstractIntegrationTest.POSTGRES.getHost() + ":"
                + AbstractIntegrationTest.POSTGRES.getMappedPort(5432) + "/"
                + (database == null ? AbstractIntegrationTest.POSTGRES.getDatabaseName() : database);
        return DriverManager.getConnection(url, user, password);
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
