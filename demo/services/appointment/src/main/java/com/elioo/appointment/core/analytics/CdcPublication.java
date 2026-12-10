package com.elioo.appointment.core.analytics;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.postgresql.PGConnection;

/**
 * What the migrator keeps in a service's database for analytics (P52, R4): the {@code cdc_<service>} login, the
 * heartbeat row, column-level {@code SELECT} on exactly the allowlisted columns, and the publication
 * {@code analytics_<service>}. Debezium creates the slot itself on first start. A table dropped from the allowlist
 * loses the login's grants in the same run (and a schema with no source its {@code USAGE}).
 *
 * <p>Every call runs in one transaction on the connection it is given (the migrator's), and is idempotent. A name
 * is quoted only after it matches {@code [a-z][a-z0-9_]{0,62}}; the password is hashed (SCRAM-SHA-256) in the driver
 * ({@code PGConnection.alterUserPassword}), so the server, its logs and {@code pg_stat_statements} never see it in
 * clear. No SQL is built from an unchecked string.
 *
 * <p>Under schema tenancy the columns published from a tenant table are the allowlisted ones that exist in that
 * schema now: a deploy that adds a column in a tenant changeset and to the allowlist together passes
 * {@link #applyDatabase} (which runs before any tenant changelog), and {@link #applyTenantSchema}, after the schema's
 * changelog, brings the table's column list and grants up to date. Without tenancy the allowlist is taken as it is, and a
 * column that does not exist fails the run.
 *
 * <p>Privileges: the migrator that runs this needs what a plain login lacks, and the DBA grants it once with
 * {@code db/analytics/bootstrap-analytics.sql}, after plan 1's tenancy bootstrap: {@code CREATE} on the database
 * ({@code CREATE PUBLICATION}), {@code CREATEROLE} (creating {@code cdc_<service>} and setting its password) and
 * {@code REPLICATION}, or the replication role with {@code ADMIN OPTION}. Column grants and {@code ALTER PUBLICATION}
 * on a tenant's tables need nothing more: {@code tenant_owner} is the migrator's. The cost is a wider deploy-time
 * credential.
 *
 * <p>Connection contract (the one {@code MigrationStep} hands over): a fresh migrator connection with auto-commit on
 * and no open transaction. A call turns auto-commit off for its own transaction, commits or rolls it back, and turns
 * auto-commit on again. A connection that is already inside a transaction is refused, never committed or rolled back
 * for its owner.
 *
 * <p>Concurrency: {@code afterTenantSchema} runs for many schemas at once, each on its own connection, and the
 * publication is one object they all change. Every call therefore takes {@code pg_advisory_xact_lock} keyed on the
 * publication name as its first statement, so changes to the publication happen one at a time, and a
 * {@link #applyDatabase} {@code SET TABLE} never overwrites a tenant added between its listing and its statement.
 */
public final class CdcPublication {

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final Pattern TENANT_SCHEMA = Pattern.compile("^t_[a-z][a-z0-9_]{1,30}$");
    private static final String TENANT_SCHEMA_SQL = "^t_[a-z][a-z0-9_]{1,30}$";
    private static final String HEARTBEAT = "platform.cdc_heartbeat";
    private static final String HEARTBEAT_COLUMNS = "(\"id\", \"beat_at\")";

    private final Allowlist allowlist;
    private final CdcSettings settings;
    private final boolean tenancy;

    public CdcPublication(Allowlist allowlist, CdcSettings settings, boolean tenancy) {
        this.allowlist = allowlist;
        this.settings = settings;
        this.tenancy = tenancy;
    }

    /** The publication, and the slot Debezium creates: {@code analytics_<service>}. */
    public static String publicationName(String service) {
        return "analytics_" + service.replace('-', '_');
    }

    /** The login Debezium connects as: {@code cdc_<service>}. */
    public static String loginName(String service) {
        return "cdc_" + service.replace('-', '_');
    }

    /**
     * Brings the database to the state the allowlist describes.
     *
     * @throws IllegalStateException for a blank password, or an allowlisted table without a primary key or with a
     *                               replica identity other than the default, named in the message
     */
    public void applyDatabase(Connection c) throws SQLException {
        applyDatabase(c, settings.databaseAlias());
    }

    /**
     * As {@link #applyDatabase(Connection)}, with the heartbeat row's id given: {@code main} for the service's own
     * database, the alias for a tenant's own database (R8).
     */
    public void applyDatabase(Connection c, String heartbeatId) throws SQLException {
        if (settings.cdcPassword() == null || settings.cdcPassword().isBlank()) {
            throw new IllegalStateException("set ANALYTICS_CDC_PASSWORD");
        }
        inTransaction(c, () -> {
            String login = quote(loginName(settings.service()));
            ensureLogin(c, login);
            ensureHeartbeat(c, login, heartbeatId);
            List<Source> sources = sources(c);
            revokeStale(c, login, sources);
            for (Source source : sources) {
                check(c, source);
                grant(c, source, login);
            }
            publish(c, quote(publicationName(settings.service())), sources);
        });
    }

    /**
     * Grants the login and publishes the allowlisted tables of one tenant schema, new or already published, before it
     * returns, so no change made in the tenant's first minutes is missed. A table already in the publication gets the
     * allowlisted columns that exist now: a column added by this release's tenant changeset joins its list and grants.
     */
    public void applyTenantSchema(Connection c, String tenantId, String schema) throws SQLException {
        if (!TENANT_SCHEMA.matcher(schema).matches()) {
            throw new IllegalArgumentException("tenant " + tenantId + ": " + schema + " is not a tenant schema name");
        }
        inTransaction(c, () -> {
            String login = quote(loginName(settings.service()));
            String publication = quote(publicationName(settings.service()));
            for (Map.Entry<String, Allowlist.Table> entry : allowlist.tables().entrySet()) {
                if (!tableExists(c, schema, entry.getKey())) {
                    continue;
                }
                Source source = new Source(schema, entry.getKey(), existing(c, schema, entry.getKey(),
                        entry.getValue().columns()));
                check(c, source);
                grant(c, source, login);
                Set<String> published = publishedColumns(c, publicationName(settings.service()), schema, entry.getKey());
                if (published == null) {
                    execute(c, "ALTER PUBLICATION " + publication + " ADD TABLE " + source.target() + " " + source.columnList());
                } else if (!published.equals(new HashSet<>(source.columns()))) {
                    // SET TABLE would replace the whole publication; dropping and adding the one table keeps the rest.
                    execute(c, "ALTER PUBLICATION " + publication + " DROP TABLE " + source.target());
                    execute(c, "ALTER PUBLICATION " + publication + " ADD TABLE " + source.target() + " " + source.columnList());
                }
            }
        });
    }

    private void ensureLogin(Connection c, String login) throws SQLException {
        String name = loginName(settings.service());
        if (!exists(c, "SELECT 1 FROM pg_roles WHERE rolname = ?", name)) {
            boolean attribute = "attribute".equals(settings.replicationGrant());
            execute(c, "CREATE ROLE " + login + " LOGIN" + (attribute ? " REPLICATION" : ""));
        }
        if (!"attribute".equals(settings.replicationGrant())) {
            execute(c, "GRANT " + quote(settings.replicationGrant()) + " TO " + login);
        } else {
            execute(c, "ALTER ROLE " + login + " REPLICATION");
        }
        // Set on every run, so a rotation reaches it. The driver hashes it (SCRAM-SHA-256) before it is sent: the
        // statement the server logs holds the verifier, never the password.
        c.unwrap(PGConnection.class).alterUserPassword(name, settings.cdcPassword().toCharArray(), "scram-sha-256");
        // Debezium connects to the one database it reads. CONNECT is on PUBLIC by default; the DBA may revoke that
        // cluster-wide (GO-LIVE), and then this grant is what lets the login in.
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT format('GRANT CONNECT ON DATABASE %I TO %s', current_database(), ?)")) {
            ps.setString(1, login);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                execute(c, rs.getString(1));
            }
        }
    }

    private void ensureHeartbeat(Connection c, String login, String heartbeatId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO " + HEARTBEAT + " (id, beat_at) VALUES (?, now()) ON CONFLICT (id) DO NOTHING")) {
            ps.setString(1, heartbeatId);
            ps.executeUpdate();
        }
        execute(c, "GRANT USAGE ON SCHEMA platform TO " + login);
        execute(c, "GRANT SELECT, UPDATE ON TABLE " + HEARTBEAT + " TO " + login);
        if (tenancy) {
            String policy = "cdc_heartbeat_" + settings.service().replace('-', '_');
            if (!exists(c, "SELECT 1 FROM pg_policies WHERE schemaname = 'platform' AND tablename = 'cdc_heartbeat'"
                    + " AND policyname = ?", policy)) {
                execute(c, "CREATE POLICY " + quote(policy) + " ON " + HEARTBEAT + " TO " + login
                        + " USING (true) WITH CHECK (true)");
            }
        }
    }

    /** Every allowlisted table in every schema it is published from. */
    private List<Source> sources(Connection c) throws SQLException {
        List<Source> sources = new ArrayList<>();
        for (Map.Entry<String, Allowlist.Table> entry : allowlist.tables().entrySet()) {
            String table = entry.getKey();
            if (tenancy) {
                for (String schema : tenantSchemasHolding(c, table)) {
                    sources.add(new Source(schema, table, existing(c, schema, table, entry.getValue().columns())));
                }
            } else {
                sources.add(new Source(settings.sourceSchema(), table, entry.getValue().columns()));
            }
        }
        return sources;
    }

    private static List<String> tenantSchemasHolding(Connection c, String table) throws SQLException {
        List<String> schemas = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT n.nspname FROM pg_namespace n WHERE n.nspname ~ ?"
                + " AND EXISTS (SELECT 1 FROM pg_class t WHERE t.relnamespace = n.oid AND t.relname = ?"
                + " AND t.relkind = 'r') ORDER BY n.nspname")) {
            ps.setString(1, TENANT_SCHEMA_SQL);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    schemas.add(rs.getString(1));
                }
            }
        }
        return schemas;
    }

    /** A table must have a primary key and the default replica identity: a column list needs the key (R1). */
    private static void check(Connection c, Source source) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT t.relreplident,"
                + " EXISTS (SELECT 1 FROM pg_index i WHERE i.indrelid = t.oid AND i.indisprimary)"
                + " FROM pg_class t JOIN pg_namespace n ON n.oid = t.relnamespace"
                + " WHERE n.nspname = ? AND t.relname = ? AND t.relkind = 'r'")) {
            ps.setString(1, source.schema());
            ps.setString(2, source.table());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("allowlisted table " + source.name() + " does not exist");
                }
                if (!rs.getBoolean(2)) {
                    throw new IllegalStateException("allowlisted table " + source.name() + " has no primary key");
                }
                if (!"d".equals(rs.getString(1))) {
                    throw new IllegalStateException("allowlisted table " + source.name()
                            + " must keep the default replica identity (its primary key)");
                }
            }
        }
    }

    /** Column-level SELECT on exactly the allowlisted columns: what was granted before is revoked first. */
    private static void grant(Connection c, Source source, String login) throws SQLException {
        execute(c, "GRANT USAGE ON SCHEMA " + quote(source.schema()) + " TO " + login);
        execute(c, "REVOKE ALL ON TABLE " + source.target() + " FROM " + login);
        execute(c, "GRANT SELECT " + source.columnList() + " ON TABLE " + source.target() + " TO " + login);
    }

    /**
     * Withdraws everything the login holds outside the current allowlist: any table (or column) privilege except the
     * heartbeat and the current sources, and {@code USAGE} on any schema that holds no source (platform stays).
     */
    private static void revokeStale(Connection c, String login, List<Source> sources) throws SQLException {
        String role = login.substring(1, login.length() - 1);
        Set<String> keep = new HashSet<>();
        keep.add(HEARTBEAT);
        Set<String> keepSchemas = new HashSet<>();
        keepSchemas.add("platform");
        for (Source source : sources) {
            keep.add(source.name());
            keepSchemas.add(source.schema());
        }
        List<String[]> relations = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT n.nspname, t.relname FROM pg_class t"
                + " JOIN pg_namespace n ON n.oid = t.relnamespace WHERE t.oid IN ("
                + "SELECT r.oid FROM pg_class r, aclexplode(r.relacl) a WHERE a.grantee = to_regrole(?)::oid"
                + " UNION SELECT k.attrelid FROM pg_attribute k, aclexplode(k.attacl) a"
                + " WHERE a.grantee = to_regrole(?)::oid) ORDER BY 1, 2")) {
            ps.setString(1, role);
            ps.setString(2, role);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    relations.add(new String[] {rs.getString(1), rs.getString(2)});
                }
            }
        }
        for (String[] relation : relations) {
            if (!keep.contains(relation[0] + "." + relation[1])) {
                execute(c, "REVOKE ALL ON TABLE " + quote(relation[0]) + "." + quote(relation[1]) + " FROM " + login);
            }
        }
        List<String> schemas = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT n.nspname FROM pg_namespace n,"
                + " aclexplode(n.nspacl) a WHERE a.grantee = to_regrole(?)::oid ORDER BY 1")) {
            ps.setString(1, role);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    schemas.add(rs.getString(1));
                }
            }
        }
        for (String schema : schemas) {
            if (!keepSchemas.contains(schema)) {
                execute(c, "REVOKE ALL ON SCHEMA " + quote(schema) + " FROM " + login);
            }
        }
    }

    private void publish(Connection c, String publication, List<Source> sources) throws SQLException {
        StringBuilder tables = new StringBuilder(HEARTBEAT + " " + HEARTBEAT_COLUMNS);
        for (Source source : sources) {
            tables.append(", ").append(source.target()).append(' ').append(source.columnList());
        }
        boolean present = exists(c, "SELECT 1 FROM pg_publication WHERE pubname = ?", publicationName(settings.service()));
        execute(c, present
                ? "ALTER PUBLICATION " + publication + " SET TABLE " + tables
                : "CREATE PUBLICATION " + publication + " FOR TABLE " + tables);
    }

    /** The columns the publication publishes from a table, or {@code null} when it does not publish the table. */
    private static Set<String> publishedColumns(Connection c, String publication, String schema, String table)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT attnames FROM pg_publication_tables"
                + " WHERE pubname = ? AND schemaname = ? AND tablename = ?")) {
            ps.setString(1, publication);
            ps.setString(2, schema);
            ps.setString(3, table);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Array names = rs.getArray(1);
                return names == null ? Set.of() : new HashSet<>(List.of((String[]) names.getArray()));
            }
        }
    }

    /**
     * The allowlisted columns that exist in a tenant table now, in the allowlist's order. A tenant changeset and the
     * allowlist may add a column in one release, and {@code afterDatabase} runs before that changeset: the column joins
     * the grants and the publication when {@link #applyTenantSchema} runs after it.
     */
    private static List<String> existing(Connection c, String schema, String table, List<String> columns)
            throws SQLException {
        Set<String> present = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT a.attname FROM pg_attribute a"
                + " JOIN pg_class t ON t.oid = a.attrelid JOIN pg_namespace n ON n.oid = t.relnamespace"
                + " WHERE n.nspname = ? AND t.relname = ? AND a.attnum > 0 AND NOT a.attisdropped")) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    present.add(rs.getString(1));
                }
            }
        }
        List<String> kept = new ArrayList<>();
        for (String column : columns) {
            if (present.contains(column)) {
                kept.add(column);
            }
        }
        return kept;
    }

    private static boolean tableExists(Connection c, String schema, String table) throws SQLException {
        return exists(c, "SELECT 1 FROM pg_class t JOIN pg_namespace n ON n.oid = t.relnamespace"
                + " WHERE n.nspname = ? AND t.relname = ? AND t.relkind = 'r'", schema, table);
    }

    private static boolean exists(Connection c, String sql, String... parameters) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                ps.setString(i + 1, parameters[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Runs a statement whose identifiers were all quoted through {@link #quote}. */
    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** An identifier in double quotes, after it matches {@code [a-z][a-z0-9_]{0,62}}. */
    private static String quote(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("not a safe database name: " + name);
        }
        return "\"" + name + "\"";
    }

    private void inTransaction(Connection c, SqlWork work) throws SQLException {
        if (!c.getAutoCommit()) {
            throw new IllegalStateException("CdcPublication needs a connection with auto-commit on and no open transaction:"
                    + " it would commit or roll back the caller's work");
        }
        c.setAutoCommit(false);
        try {
            lock(c);
            work.run();
            c.commit();
        } catch (SQLException | RuntimeException e) {
            try {
                c.rollback();
            } catch (SQLException rollback) {
                e.addSuppressed(rollback);
            }
            restoreAutoCommit(c, e);
            throw e;
        }
        c.setAutoCommit(true);
    }

    private static void restoreAutoCommit(Connection c, Exception failure) {
        try {
            c.setAutoCommit(true);
        } catch (SQLException e) {
            failure.addSuppressed(e);
        }
    }

    /** Serialises every change to this service's publication, across connections, until the transaction ends. */
    private void lock(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
            ps.setString(1, publicationName(settings.service()));
            ps.execute();
        }
    }

    @FunctionalInterface
    private interface SqlWork {
        void run() throws SQLException;
    }

    /** One table in one schema, with the columns published from it. */
    private record Source(String schema, String table, List<String> columns) {

        String name() {
            return schema + "." + table;
        }

        String target() {
            return quote(schema) + "." + quote(table);
        }

        String columnList() {
            List<String> quoted = new ArrayList<>();
            for (String column : columns) {
                quoted.add(quote(column));
            }
            return "(" + String.join(", ", quoted) + ")";
        }
    }
}
