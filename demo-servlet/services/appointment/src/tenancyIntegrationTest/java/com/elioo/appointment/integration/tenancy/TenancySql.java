package com.elioo.appointment.integration.tenancy;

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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.elioo.appointment.core.migrate.MigrateProperties;
import com.elioo.appointment.core.migrate.MigrationStep;
import com.elioo.appointment.core.migrate.MigrationSteps;
import com.elioo.appointment.core.tenancy.TenancyProperties;
import com.elioo.appointment.core.tenancy.TenantDatabase;
import com.elioo.appointment.core.tenancy.TenantMode;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.core.tenancy.TenantRecord;
import com.elioo.appointment.core.tenancy.TenantSchemaMigrator;
import com.elioo.appointment.core.tenancy.TenantStatus;
import com.elioo.appointment.integration.AbstractIntegrationTest;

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
    /**
     * The service's context and logins in the test databases. A login is a JDBC user name as it stands and a quoted
     * identifier in SQL ({@link #quote}): the service's name may hold a {@code -}.
     */
    public static final String CONTEXT = "appointment";
    public static final String SERVICE = "appointment";
    public static final String APP_LOGIN = "app_appointment";
    /** Logins are cluster-wide: the same password as {@code DatabaseRolesIntegrationTest} sets, so neither undoes the other. */
    public static final String APP_PASSWORD = "secret";
    /** The migrator's login, and the password every test gives it (cluster-wide, like the app login's). */
    public static final String MIGRATOR_LOGIN = "migrator_appointment";
    public static final String MIGRATOR_PASSWORD = "secret";
    /**
     * The kit's own tests' tenant changelog: the service's tenant changelog, then {@code migrate_probe(id uuid, label text)},
     * so a migrate test has a changeset to apply and roll back while the service's tenant changelog has none.
     */
    public static final String TEST_TENANT_CHANGELOG = "db/changelog/tenant-test/db.changelog-tenant-test.yaml";

    /**
     * Which tenants each test database holds, as {@code tenancy/test-tenants.json} places them: {@code alpha}, {@code beta},
     * {@code north-clinic}, {@code gamma} (suspended) and {@code omega} (provisioning) in {@code shared-1}, and
     * {@code delta} on its own.
     */
    private static final Map<String, List<String>> TENANTS = Map.of(
            SHARED_ALIAS, List.of("alpha", "beta", "north-clinic", "gamma", "omega"),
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

    /** The test tenants a database holds. */
    public static List<String> tenantsOf(String alias) {
        return TENANTS.getOrDefault(alias, List.of());
    }

    /** The R2DBC URL of a database on the container (the reactive stack's pools). */
    public static String r2dbcUrl(String database) {
        return "r2dbc:postgresql://" + AbstractIntegrationTest.POSTGRES.getHost() + ":"
                + AbstractIntegrationTest.POSTGRES.getMappedPort(5432) + "/" + database;
    }

    /** The JDBC URL of a database on the container. */
    public static String jdbcUrl(String database) {
        return "jdbc:postgresql://" + AbstractIntegrationTest.POSTGRES.getHost() + ":"
                + AbstractIntegrationTest.POSTGRES.getMappedPort(5432) + "/" + database;
    }

    /**
     * Makes the two test databases ready for the tenancy tests, however often and from whichever class it is asked
     * (idempotent, shared: the tenancy test bases and the layer's {@code TestTenancy} call it). Each database is
     * bootstrapped; every test tenant is provisioned where {@link #TENANTS} places it; each tenant schema gets
     * {@code tenant_probe(id uuid, label text)}, created as {@code tenant_owner}; the app login gets its password and,
     * in {@code shared-1}, the service's own schema, where the kit's own tests create their probe tables (test-only: a
     * service with tenancy has no such schema).
     */
    public static synchronized void prepareTestTenants() throws SQLException {
        createDatabase(OWN_DATABASE);
        for (Map.Entry<String, List<String>> entry : TENANTS.entrySet()) {
            try (Connection superuser = superuser(databaseOf(entry.getKey())); Statement statement = superuser.createStatement()) {
                bootstrap(superuser);
                statement.execute("ALTER ROLE " + quote(APP_LOGIN) + " PASSWORD '" + APP_PASSWORD + "'");
                statement.execute("ALTER ROLE " + quote(MIGRATOR_LOGIN) + " PASSWORD '" + MIGRATOR_PASSWORD + "'");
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
                    statement.execute("GRANT USAGE, CREATE ON SCHEMA " + CONTEXT + " TO " + quote(APP_LOGIN));
                    statement.execute("GRANT ALL ON ALL TABLES IN SCHEMA " + CONTEXT + " TO " + quote(APP_LOGIN));
                    statement.execute("GRANT ALL ON ALL SEQUENCES IN SCHEMA " + CONTEXT + " TO " + quote(APP_LOGIN));
                    statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE " + owner + " IN SCHEMA " + CONTEXT
                            + " GRANT ALL ON TABLES TO " + quote(APP_LOGIN));
                    statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE " + owner + " IN SCHEMA " + CONTEXT
                            + " GRANT ALL ON SEQUENCES TO " + quote(APP_LOGIN));
                }
            }
        }
    }

    /** A database of its own for one test, {@code <prefix>_<random>}, bootstrapped; the migrator's password is set. */
    public static String freshDatabase(String prefix) throws SQLException {
        String name = createDatabase(prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        try (Connection superuser = superuser(name); Statement statement = superuser.createStatement()) {
            bootstrap(superuser);
            statement.execute("ALTER ROLE " + quote(MIGRATOR_LOGIN) + " PASSWORD '" + MIGRATOR_PASSWORD + "'");
            statement.execute("ALTER ROLE " + quote(APP_LOGIN) + " PASSWORD '" + APP_PASSWORD + "'");
        }
        return name;
    }

    /**
     * A database of its own for one identity-only test (R20), {@code <prefix>_<random>}, owned by the migrator's login, as
     * a service with one schema has its database: the migrator creates the schema and its tables, and the tenancy
     * bootstrap (a schema per tenant's) is not run. Both logins exist, with the tests' passwords.
     */
    public static String migratorDatabase(String prefix) throws SQLException {
        String name = createDatabase(prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        try (Connection admin = superuser(null); Statement statement = admin.createStatement()) {
            for (String login : List.of(MIGRATOR_LOGIN, APP_LOGIN)) {
                statement.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '" + login
                        + "') THEN CREATE ROLE " + quote(login) + " LOGIN; END IF; END $$");
            }
            statement.execute("ALTER ROLE " + quote(MIGRATOR_LOGIN) + " PASSWORD '" + MIGRATOR_PASSWORD + "'");
            statement.execute("ALTER ROLE " + quote(APP_LOGIN) + " PASSWORD '" + APP_PASSWORD + "'");
            statement.execute("ALTER DATABASE " + name + " OWNER TO " + quote(MIGRATOR_LOGIN));
        }
        return name;
    }

    /** The ids of the changesets Liquibase applied to a database, in the order it applied them. */
    public static List<String> appliedChangesets(String database) throws SQLException {
        List<String> ids = new ArrayList<>();
        try (Connection superuser = superuser(database); Statement statement = superuser.createStatement();
                ResultSet rows = statement.executeQuery("SELECT id FROM databasechangelog ORDER BY orderexecuted")) {
            while (rows.next()) {
                ids.add(rows.getString(1));
            }
        }
        return ids;
    }

    /** Each table of {@code schema} in a database, with the role that owns it. */
    public static Map<String, String> tableOwners(String database, String schema) throws SQLException {
        Map<String, String> owners = new LinkedHashMap<>();
        try (Connection superuser = superuser(database); PreparedStatement statement = superuser.prepareStatement(
                "SELECT tablename, tableowner FROM pg_tables WHERE schemaname = ? ORDER BY tablename")) {
            statement.setString(1, schema);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    owners.put(rows.getString(1), rows.getString(2));
                }
            }
        }
        return owners;
    }

    /** Provisions tenants for the service's context in a database, as the registry does. */
    public static void provision(String database, String... slugs) throws SQLException {
        try (Connection superuser = superuser(database)) {
            for (String slug : slugs) {
                provision(superuser, slug, CONTEXT, SERVICE);
            }
        }
    }

    /** The tenancy settings of a migrate run: each alias names a database on the container, reached as the app login. */
    public static TenancyProperties tenancy(Map<String, String> databaseByAlias) {
        Map<String, TenantDatabase> databases = new LinkedHashMap<>();
        databaseByAlias.forEach((alias, database) ->
                databases.put(alias, new TenantDatabase(jdbcUrl(database), null, APP_LOGIN, APP_PASSWORD, 2)));
        return new TenancyProperties(true, CONTEXT, null, null, null, null, null, null,
                databaseByAlias.keySet().iterator().next(), databases, null);
    }

    /** The migrate settings of a test run: the migrator's login, {@code parallelism} schemas at once. */
    public static MigrateProperties migrate(int parallelism) {
        return new MigrateProperties("deploy", MIGRATOR_LOGIN, MIGRATOR_PASSWORD, parallelism, Duration.ofMinutes(1),
                Duration.ofSeconds(5));
    }

    /** A migrator over those databases with the test tenant changelog ({@link #TEST_TENANT_CHANGELOG}) and no steps. */
    public static TenantSchemaMigrator migrator(Map<String, String> databaseByAlias) {
        return new TenantSchemaMigrator(tenancy(databaseByAlias), migrate(2), SERVICE, Clock.systemUTC(),
                new MigrationSteps(new DefaultListableBeanFactory().getBeanProvider(MigrationStep.class)),
                TEST_TENANT_CHANGELOG);
    }

    /** An active tenant placed, for the service's context, on {@code alias}. */
    public static TenantRecord tenant(String slug, String alias) {
        return new TenantRecord(slug, null, Set.of(TenantMode.ORGANIZATION), new TenantRecord.Identity(null, null, List.of()),
                List.of(), Map.of(CONTEXT, new TenantRecord.Placement(alias, TenantNames.schema(slug))), TenantStatus.ACTIVE,
                null, null, null, Instant.parse("2026-12-08T09:00:00Z"));
    }

    /**
     * Applies {@code ref/} and {@code platform/} to {@code shared-1} (the container's own database) once, however often it
     * is asked: the platform tables the kit's tests write through tenant transactions.
     */
    public static synchronized void migratePlatform() throws SQLException {
        prepareTestTenants();
        migrator(Map.of(SHARED_ALIAS, databaseOf(SHARED_ALIAS))).migrateShared(SHARED_ALIAS);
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

    /**
     * Runs the bootstrap as it renders for another service, whose name may hold a {@code -}: its logins are
     * {@code app_<service>} and {@code migrator_<service>}. It is idempotent.
     */
    public static void bootstrap(Connection superuser, String service) throws SQLException {
        run(superuser, script(BOOTSTRAP, service));
    }

    /**
     * A DBA script on the classpath as it renders for another service: the rendered service's two logins renamed to
     * {@code service}'s, nothing else changed.
     */
    public static String script(String resource, String service) {
        requireService(service);
        return read(resource)
                .replace("app_" + SERVICE, "app_" + service)
                .replace("migrator_" + SERVICE, "migrator_" + service);
    }

    /** A name as a quoted SQL identifier, as Postgres' {@code quote_ident} writes one: a login may hold a {@code -}. */
    public static String quote(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    /** Provisions one tenant for one service context in the connection's database; it is idempotent. */
    public static void provision(Connection superuser, String slug, String context, String service)
            throws SQLException {
        TenantNames.role(slug, context, false);   // refuses a slug or context outside the contract's forms
        requireService(service);
        String sql = read(PROVISION)
                .replace("${slug}", slug)
                .replace("${schema}", TenantNames.schema(slug))
                .replace("${context}", context)
                .replace("${service}", service);
        run(superuser, sql);
    }

    private static void requireService(String service) {
        if (service == null || !service.matches("[a-z][a-z0-9-]{0,40}")) {
            throw new IllegalArgumentException("A service is [a-z][a-z0-9-]{0,40}");
        }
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
