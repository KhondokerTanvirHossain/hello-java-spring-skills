package com.elioo.tenants.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import javax.sql.DataSource;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.tenant.Slug;

/**
 * Creates and drops a tenant's schema and roles in one context database (T§5.6 step 2, R11): plan 1's
 * {@code provision-tenant.sql} in code, statement for statement. A change to that reference is a change here.
 *
 * <p>It runs as {@code tenant_provisioner}. Every name is built by {@link Slug} from a validated slug and context
 * and quoted as Postgres' {@code quote_ident} does, never taken from input text as it came. Both operations run in
 * one transaction and can be run again.
 */
public class DatabaseProvisioner {

    private static final String OWNER = "tenant_owner";
    private static final List<String> SHARED_ROLES = List.of("ref_reader", "tenant_platform");

    private final ContextDatabases databases;

    public DatabaseProvisioner(ContextDatabases databases) {
        this.databases = databases;
    }

    /**
     * Makes the tenant's schema and its two roles in this context's database, and lets each service's login switch to
     * them. A second run changes nothing.
     *
     * @throws IllegalArgumentException the slug, context or a service is not a name this builds a role from
     * @throws IllegalStateException    the alias is not configured
     * @throws StepFailedException      the database refused, naming the alias and the SQLState
     */
    public void provision(String alias, String slug, String context, List<String> services) {
        requireNames(slug, context);
        services.forEach(DatabaseProvisioner::requireService);
        String schema = quote(Slug.schema(slug));
        String rwName = Slug.role(slug, context, false);
        String roName = Slug.role(slug, context, true);
        String rw = quote(rwName);
        String ro = quote(roName);
        inTransaction(alias, connection -> {
            try (Statement statement = connection.createStatement()) {
                // The roles it creates are granted back to it, so it can grant and drop them (Postgres 16+).
                statement.execute("SET LOCAL createrole_self_grant = 'set, inherit'");
                statement.execute("CREATE SCHEMA IF NOT EXISTS " + schema + " AUTHORIZATION " + OWNER);
                for (String name : List.of(rwName, roName)) {
                    if (!roleExists(connection, name)) {
                        statement.execute("CREATE ROLE " + quote(name) + " NOLOGIN");
                    }
                }
                statement.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + rw + ", " + ro);
                statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE " + OWNER + " IN SCHEMA " + schema
                        + " GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO " + rw);
                statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE " + OWNER + " IN SCHEMA " + schema
                        + " GRANT USAGE, SELECT ON SEQUENCES TO " + rw);
                statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE " + OWNER + " IN SCHEMA " + schema
                        + " GRANT SELECT ON TABLES TO " + ro);
                String shared = String.join(", ", SHARED_ROLES.stream().map(DatabaseProvisioner::quote).toList());
                statement.execute("GRANT " + shared + " TO " + rw + ", " + ro);
                for (String service : services) {
                    statement.execute("GRANT " + rw + ", " + ro + " TO " + quote("app_" + service)
                            + " WITH INHERIT FALSE, SET TRUE");
                }
            }
        });
    }

    /**
     * Removes the tenant's schema with its tables, and its two roles. What is not there is skipped, so a second run
     * (or a run for a tenant never provisioned) does nothing.
     *
     * @throws IllegalArgumentException the slug or context is not a name this builds a role from
     * @throws IllegalStateException    the alias is not configured
     * @throws StepFailedException      the database refused, naming the alias and the SQLState
     */
    public void drop(String alias, String slug, String context) {
        requireNames(slug, context);
        String schema = quote(Slug.schema(slug));
        inTransaction(alias, connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                for (String name : List.of(Slug.role(slug, context, false), Slug.role(slug, context, true))) {
                    if (roleExists(connection, name)) {
                        statement.execute("DROP OWNED BY " + quote(name));
                    }
                    statement.execute("DROP ROLE IF EXISTS " + quote(name));
                }
            }
        });
    }

    private void inTransaction(String alias, Work work) {
        DataSource dataSource = databases.of(alias);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                work.run(connection);
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new StepFailedException("the context database '" + alias + "' refused: SQLState " + e.getSQLState(), e);
        }
    }

    private static boolean roleExists(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname = ?")) {
            statement.setString(1, name);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void requireNames(String slug, String context) {
        if (!Slug.valid(slug)) {
            throw new IllegalArgumentException("Not a tenant slug");
        }
        if (!RegistryProperties.validContextName(context)) {
            throw new IllegalArgumentException("Not a context name");
        }
    }

    /** A service name of at most 59 characters: its login {@code app_<service>} must fit Postgres' 63 bytes. */
    static void requireService(String service) {
        if (!RegistryProperties.validServiceName(service)) {
            throw new IllegalArgumentException("Not a service name");
        }
    }

    /** Postgres' {@code quote_ident} for a name that must be quoted: wrapped in double quotes, each one inside doubled. */
    static String quote(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    @FunctionalInterface
    private interface Work {
        void run(Connection connection) throws SQLException;
    }
}
