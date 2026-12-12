package com.elioo.tenants.support;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One context's Postgres 17 with the database {@code clinic}, set up as a DBA sets one up: plan 1's
 * {@code bootstrap.sql} once per service (appointment, then billing), then the registry's
 * {@code docker/context-db-bootstrap.sql} with {@code tenant_provisioner}'s password as the variable
 * {@code PROVISIONER_PASSWORD}, both through {@code psql} inside the container. The service logins get the
 * password equal to their name, so a test can sign in as {@code app_appointment} or {@code migrator_appointment}.
 */
public final class ContextDatabase implements AutoCloseable {

    public static final String DATABASE = "clinic";
    public static final String PROVISIONER = "tenant_provisioner";
    public static final String PROVISIONER_PASSWORD = "tenant_provisioner_local";
    public static final List<String> SERVICES = List.of("appointment", "billing");

    private static final String SUPERUSER = "postgres";

    private final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName(DATABASE)
            .withUsername(SUPERUSER)
            .withPassword(SUPERUSER)
            .withCopyFileToContainer(MountableFile.forHostPath("docker/context-db-bootstrap.sql"), "/work/context-db-bootstrap.sql");

    /** Starts the container and runs both bootstrap scripts. */
    public ContextDatabase start() {
        postgres.start();
        try {
            for (String service : SERVICES) {
                Path rendered = Files.createTempFile("bootstrap-" + service, ".sql");
                try {
                    Files.writeString(rendered, bootstrapSql().replace("{{service}}", service));
                    postgres.copyFileToContainer(MountableFile.forHostPath(rendered), "/work/bootstrap-" + service + ".sql");
                } finally {
                    Files.deleteIfExists(rendered);
                }
                psql(DATABASE, "-f", "/work/bootstrap-" + service + ".sql");
            }
            // How a DBA runs it: psql as the superuser, the database name and the password from the secret store as
            // the variables DBNAME and PROVISIONER_PASSWORD.
            psql(DATABASE, "-v", "DBNAME=" + DATABASE, "-v", "PROVISIONER_PASSWORD=" + PROVISIONER_PASSWORD,
                    "-f", "/work/context-db-bootstrap.sql");
        } catch (IOException e) {
            throw new IllegalStateException("could not render bootstrap.sql", e);
        }
        for (String service : SERVICES) {
            asSuperuser("ALTER ROLE app_" + service + " PASSWORD 'app_" + service + "'",
                    "ALTER ROLE migrator_" + service + " PASSWORD 'migrator_" + service + "'");
        }
        return this;
    }

    private static String bootstrapSql() throws IOException {
        try (InputStream in = ContextDatabase.class.getResourceAsStream("/tenancy/bootstrap.sql")) {
            if (in == null) {
                throw new IllegalStateException("tenancy/bootstrap.sql is not on the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void psql(String database, String... args) {
        ExecResult result = execPsql(database, args);
        if (result.getExitCode() != 0) {
            throw new IllegalStateException("psql failed: " + result.getStderr());
        }
    }

    private ExecResult execPsql(String database, String... args) {
        String[] command = new String[args.length + 8];
        String[] head = {"psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", SUPERUSER, "-d", database};
        System.arraycopy(head, 0, command, 0, head.length);
        System.arraycopy(args, 0, command, head.length, args.length);
        try {
            return postgres.execInContainer(command);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Creates a second database on this server and runs plan 1's {@code bootstrap.sql} of the first service in it, as
     * a DBA prepares one more context database on a server that has one already.
     */
    public void createDatabase(String database) {
        asSuperuser("CREATE DATABASE \"" + database + "\"");
        psql(database, "-f", "/work/bootstrap-" + SERVICES.getFirst() + ".sql");
    }

    /**
     * Runs {@code docker/context-db-bootstrap.sql} through {@code psql} in this database with these variables
     * ({@code NAME=value}, each passed as {@code -v}), and returns what psql did, a failure included.
     */
    public ExecResult runProvisionerBootstrap(String database, String... variables) {
        String[] args = new String[variables.length * 2 + 2];
        for (int i = 0; i < variables.length; i++) {
            args[i * 2] = "-v";
            args[i * 2 + 1] = variables[i];
        }
        args[args.length - 2] = "-f";
        args[args.length - 1] = "/work/context-db-bootstrap.sql";
        return execPsql(database, args);
    }

    /** The JDBC URL of the database. */
    public String jdbcUrl() {
        return postgres.getJdbcUrl();
    }

    /** A connection as this login (the password of a bootstrapped login is its name). */
    public Connection connect(String user, String password) throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), user, password);
    }

    /** A connection as this login to another database of this server. */
    public Connection connect(String database, String user, String password) throws SQLException {
        String url = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
                + "/" + database;
        return DriverManager.getConnection(url, user, password);
    }

    /** A connection as the login of a bootstrapped role, whose password is its name. */
    public Connection connectAs(String login) throws SQLException {
        return connect(login, login);
    }

    /** A connection as the superuser. */
    public Connection superuser() throws SQLException {
        return connect(SUPERUSER, SUPERUSER);
    }

    /** Runs these statements as the superuser. */
    public void asSuperuser(String... statements) {
        try (Connection connection = superuser(); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        postgres.stop();
    }
}
