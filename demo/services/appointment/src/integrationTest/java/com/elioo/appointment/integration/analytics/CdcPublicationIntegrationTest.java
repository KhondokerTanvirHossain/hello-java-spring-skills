package com.elioo.appointment.integration.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.elioo.appointment.core.analytics.Allowlist;
import com.elioo.appointment.core.analytics.CdcPublication;
import com.elioo.appointment.core.analytics.CdcSettings;

/**
 * The migrator's analytics publication (P52, R4) against a real Postgres with {@code wal_level=logical}.
 * The superuser stands in for the migrator; no Spring context.
 */
@Testcontainers
@DisplayName("CdcPublication")
class CdcPublicationIntegrationTest {

    private static final String PASSWORD = "cdc-secret";
    private static final String PUBLICATION = "analytics_clinic";
    private static final int PARALLEL = 8;
    private static final int PER_THREAD = 6;
    private static final int ROUNDS = 40;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withCommand("postgres", "-c", "wal_level=logical");

    @BeforeEach
    void cleanDatabase() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("DROP PUBLICATION IF EXISTS " + PUBLICATION);
            for (String schema : List.of("clinic", "platform", "t_acme", "t_north_east", "t_new")) {
                s.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
            for (String schema : schemas(c, "t_par%")) {
                s.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
            if (exists(c, "SELECT 1 FROM pg_roles WHERE rolname = 'cdc_clinic'")) {
                s.execute("DROP OWNED BY cdc_clinic");
                s.execute("DROP ROLE cdc_clinic");
            }
            s.execute("CREATE SCHEMA platform");
            s.execute("CREATE TABLE platform.cdc_heartbeat (id character varying(32) NOT NULL PRIMARY KEY,"
                    + " beat_at timestamptz NOT NULL, tenant_id character varying(32))");
            s.execute("CREATE SCHEMA clinic");
            appointmentTable(s, "clinic");
            s.execute("CREATE TABLE clinic.nokey (id uuid, note text)");
            s.execute("CREATE TABLE clinic.outbox_event (id uuid PRIMARY KEY, payload text)");
            s.execute("CREATE TABLE clinic.idempotency_key (scope text, idem_key text, PRIMARY KEY (scope, idem_key))");
        }
    }

    @Test
    @DisplayName("the publication lists exactly the allowlisted columns")
    void publicationListsExactlyTheAllowlistedColumns() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(publishedColumns(c, "clinic", "appointment")).containsExactly("id", "doctor_id", "starts_at");
            assertThat(publishedColumns(c, "platform", "cdc_heartbeat")).containsExactly("id", "beat_at");
        }
    }

    @Test
    @DisplayName("the heartbeat is published and writable by the CDC login only")
    void heartbeatIsPublishedAndWritableByTheCdcLoginOnly() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            assertThat(s.executeUpdate("UPDATE platform.cdc_heartbeat SET beat_at = now() WHERE id = 'main'")).isEqualTo(1);
            assertThatThrownBy(() -> s.executeUpdate("UPDATE clinic.appointment SET doctor_id = null"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    @DisplayName("the CDC login reads only the allowlisted columns")
    void cdcLoginReadsOnlyAllowlistedColumns() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id, doctor_id FROM clinic.appointment").close();
            assertThatThrownBy(() -> s.executeQuery("SELECT reason FROM clinic.appointment"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    @DisplayName("a table removed from the allowlist loses its grants")
    void removedTableLosesItsGrants() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE clinic.visit (id uuid PRIMARY KEY, note text)");
            Allowlist both = new Allowlist(1, Map.of(
                    "appointment", new Allowlist.Table(List.of("id", "doctor_id"), List.of(), Map.of()),
                    "visit", new Allowlist.Table(List.of("id"), List.of(), Map.of())));
            new CdcPublication(both, settings(PASSWORD), false).applyDatabase(c);
            publication(false, "id", "doctor_id").applyDatabase(c);
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id FROM clinic.appointment").close();
            assertThatThrownBy(() -> s.executeQuery("SELECT id FROM clinic.visit"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
    }

    @Test
    @DisplayName("the CDC login has REPLICATION")
    void cdcLoginHasReplication() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(exists(c, "SELECT 1 FROM pg_roles WHERE rolname = 'cdc_clinic' AND rolreplication AND rolcanlogin"))
                    .isTrue();
        }
    }

    @Test
    @DisplayName("the CDC password is stored as a SCRAM verifier and the login may connect to the database")
    void passwordIsHashedByTheDriverAndConnectIsGranted() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(exists(c, "SELECT 1 FROM pg_authid WHERE rolname = 'cdc_clinic'"
                    + " AND rolpassword LIKE 'SCRAM-SHA-256$%'")).isTrue();
            assertThat(exists(c, "SELECT 1 FROM pg_database d, aclexplode(d.datacl) a WHERE d.datname = current_database()"
                    + " AND a.grantee = 'cdc_clinic'::regrole AND a.privilege_type = 'CONNECT'")).isTrue();
        }
    }

    @Test
    @DisplayName("with tenancy, a column the allowlist adds before the tenant changeset does is skipped, then published")
    void anAllowlistedColumnNotYetInATenantSchemaDoesNotBlockTheDatabaseApply() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            enableHeartbeatRowSecurity(s);
            s.execute("CREATE SCHEMA t_acme");
            s.execute("CREATE TABLE t_acme.appointment (id uuid PRIMARY KEY, doctor_id uuid, starts_at timestamptz)");
            s.execute("CREATE SCHEMA t_north_east");
            appointmentTable(s, "t_north_east");

            publication(true, "id", "doctor_id", "reason").applyDatabase(c);

            assertThat(publishedColumns(c, "t_acme", "appointment")).containsExactly("id", "doctor_id");
            assertThat(publishedColumns(c, "t_north_east", "appointment")).containsExactly("id", "doctor_id", "reason");

            s.execute("ALTER TABLE t_acme.appointment ADD COLUMN reason text");
            publication(true, "id", "doctor_id", "reason").applyTenantSchema(c, "acme", "t_acme");

            assertThat(publishedColumns(c, "t_acme", "appointment")).containsExactly("id", "doctor_id", "reason");
            assertThat(publishedColumns(c, "t_north_east", "appointment")).containsExactly("id", "doctor_id", "reason");
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id, reason FROM t_acme.appointment").close();
        }
    }

    @Test
    @DisplayName("a changed allowlist sets the new list on the next run")
    void reapplyAfterAllowlistChangeSetsTheNewList() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);
            publication(false, "id", "starts_at").applyDatabase(c);

            assertThat(publishedColumns(c, "clinic", "appointment")).containsExactly("id", "starts_at");
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id, starts_at FROM clinic.appointment").close();
            assertThatThrownBy(() -> s.executeQuery("SELECT doctor_id FROM clinic.appointment"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    @DisplayName("a table without a primary key is refused, by name")
    void tableWithoutPrimaryKeyIsRefused() throws SQLException {
        Allowlist allowlist = new Allowlist(1, Map.of("nokey", new Allowlist.Table(List.of("id"), List.of(), Map.of())));
        try (Connection c = superuser()) {
            assertThatThrownBy(() -> new CdcPublication(allowlist, settings(PASSWORD), false).applyDatabase(c))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("clinic.nokey");
        }
    }

    @Test
    @DisplayName("a blank password is refused")
    void blankPasswordIsRefused() throws SQLException {
        try (Connection c = superuser()) {
            assertThatThrownBy(() -> new CdcPublication(allowlist("id"), settings(" "), false).applyDatabase(c))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ANALYTICS_CDC_PASSWORD");
        }
    }

    @Test
    @DisplayName("tenant schemas are published and granted")
    void tenantSchemasArePublishedAndGranted() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            enableHeartbeatRowSecurity(s);
            for (String schema : List.of("t_acme", "t_north_east")) {
                s.execute("CREATE SCHEMA " + schema);
                appointmentTable(s, schema);
            }
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(publishedColumns(c, "t_acme", "appointment")).containsExactly("id", "doctor_id", "starts_at");
            assertThat(publishedColumns(c, "t_north_east", "appointment")).containsExactly("id", "doctor_id", "starts_at");
            assertThat(exists(c, "SELECT 1 FROM pg_publication_tables WHERE schemaname = 'clinic'")).isFalse();
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id FROM t_north_east.appointment").close();
            assertThat(s.executeUpdate("UPDATE platform.cdc_heartbeat SET beat_at = now() WHERE id = 'main'")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("a new tenant's tables are published before the call returns")
    void tenantTablesArePublishedBeforeTheStepReturns() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);
            s.execute("CREATE SCHEMA t_new");
            appointmentTable(s, "t_new");

            publication(true, "id", "doctor_id", "starts_at").applyTenantSchema(c, "new", "t_new");

            assertThat(publishedColumns(c, "t_new", "appointment")).containsExactly("id", "doctor_id", "starts_at");
        }
        try (Connection cdc = login(PASSWORD); Statement s = cdc.createStatement()) {
            s.executeQuery("SELECT id FROM t_new.appointment").close();
        }
    }

    @Test
    @DisplayName("applying a tenant schema twice is harmless")
    void applyTenantSchemaTwiceIsHarmless() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);
            s.execute("CREATE SCHEMA t_new");
            appointmentTable(s, "t_new");
            CdcPublication publication = publication(true, "id", "doctor_id", "starts_at");

            publication.applyTenantSchema(c, "new", "t_new");
            publication.applyTenantSchema(c, "new", "t_new");

            assertThat(publishedColumns(c, "t_new", "appointment")).containsExactly("id", "doctor_id", "starts_at");
        }
    }

    @Test
    @DisplayName("infrastructure tables are never published")
    void infrastructureTablesAreNeverPublished() throws SQLException {
        try (Connection c = superuser()) {
            publication(false, "id", "doctor_id", "starts_at").applyDatabase(c);

            assertThat(exists(c, "SELECT 1 FROM pg_publication_tables WHERE tablename IN ('outbox_event', 'idempotency_key')"))
                    .isFalse();
        }
    }

    @Test
    @DisplayName("tenant schemas applied in parallel are all published, with no error")
    void tenantSchemasAppliedInParallelAreAllPublished() throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);
            for (int i = 0; i < PARALLEL; i++) {
                s.execute("CREATE SCHEMA t_par" + i);
                appointmentTable(s, "t_par" + i);
            }
        }
        CyclicBarrier together = new CyclicBarrier(PARALLEL);
        List<Callable<Void>> work = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) {
            String schema = "t_par" + i;
            work.add(() -> {
                try (Connection c = superuser()) {
                    together.await(30, TimeUnit.SECONDS);
                    publication(true, "id", "doctor_id", "starts_at").applyTenantSchema(c, schema, schema);
                }
                return null;
            });
        }
        runAll(work);

        try (Connection c = superuser()) {
            for (int i = 0; i < PARALLEL; i++) {
                assertThat(publishedColumns(c, "t_par" + i, "appointment")).containsExactly("id", "doctor_id", "starts_at");
            }
        }
    }

    @Test
    @DisplayName("a database apply racing tenant schemas never drops a tenant's table")
    void databaseApplyRacingTenantSchemasKeepsEveryTable() throws Exception {
        try (Connection c = superuser()) {
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);
        }
        CyclicBarrier together = new CyclicBarrier(PARALLEL + 1);
        List<Callable<Void>> work = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) {
            int thread = i;
            work.add(() -> {
                try (Connection c = superuser(); Statement s = c.createStatement()) {
                    together.await(30, TimeUnit.SECONDS);
                    for (int j = 0; j < PER_THREAD; j++) {
                        String schema = "t_par" + thread + "_" + j;
                        s.execute("CREATE SCHEMA " + schema);
                        appointmentTable(s, schema);
                        publication(true, "id", "doctor_id", "starts_at").applyTenantSchema(c, schema, schema);
                    }
                }
                return null;
            });
        }
        work.add(() -> {
            try (Connection c = superuser()) {
                together.await(30, TimeUnit.SECONDS);
                for (int round = 0; round < ROUNDS; round++) {
                    publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);
                }
            }
            return null;
        });
        runAll(work);

        try (Connection c = superuser()) {
            for (int i = 0; i < PARALLEL; i++) {
                for (int j = 0; j < PER_THREAD; j++) {
                    assertThat(publishedColumns(c, "t_par" + i + "_" + j, "appointment"))
                            .containsExactly("id", "doctor_id", "starts_at");
                }
            }
        }
    }

    @Test
    @DisplayName("applyTenantSchema waits for the publication's lock and publishes once it is released")
    void applyTenantSchemaWaitsForThePublicationLock() throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            publication(true, "id", "doctor_id", "starts_at").applyDatabase(c);
            s.execute("CREATE SCHEMA t_new");
            appointmentTable(s, "t_new");
        }

        assertWaitsForTheLock(c -> publication(true, "id", "doctor_id", "starts_at").applyTenantSchema(c, "new", "t_new"),
                observer -> assertThat(exists(observer, "SELECT 1 FROM pg_publication_tables WHERE pubname = '"
                        + PUBLICATION + "' AND schemaname = 't_new'")).as("published while the lock is held").isFalse());

        try (Connection c = superuser()) {
            assertThat(publishedColumns(c, "t_new", "appointment")).containsExactly("id", "doctor_id", "starts_at");
        }
    }

    @Test
    @DisplayName("applyDatabase waits for the publication's lock and publishes once it is released")
    void applyDatabaseWaitsForThePublicationLock() throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA t_new");
            appointmentTable(s, "t_new");
        }

        assertWaitsForTheLock(c -> publication(true, "id", "doctor_id", "starts_at").applyDatabase(c),
                observer -> assertThat(exists(observer, "SELECT 1 FROM pg_publication WHERE pubname = '" + PUBLICATION + "'"))
                        .as("publication made while the lock is held").isFalse());

        try (Connection c = superuser()) {
            assertThat(publishedColumns(c, "t_new", "appointment")).containsExactly("id", "doctor_id", "starts_at");
        }
    }

    /**
     * One connection holds the publication's advisory lock in an open transaction. The call runs on another connection:
     * it must show up in {@code pg_locks} waiting for an advisory lock and not finish, while {@code whileHeld} sees none of
     * its work; after the holder commits, it must finish. With no {@code lock()} in the call there is no waiting, and
     * the wait is never seen.
     */
    private static void assertWaitsForTheLock(SqlCall call, SqlCheck whileHeld) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = superuser(); Connection observer = superuser()) {
            holder.setAutoCommit(false);
            try (Statement s = holder.createStatement()) {
                s.execute("SELECT pg_advisory_xact_lock(hashtextextended('" + PUBLICATION + "', 0))");
            }
            CompletableFuture<Integer> pid = new CompletableFuture<>();
            Future<Void> running = pool.submit(() -> {
                try (Connection c = superuser(); Statement s = c.createStatement()) {
                    try (ResultSet rs = s.executeQuery("SELECT pg_backend_pid()")) {
                        rs.next();
                        pid.complete(rs.getInt(1));
                    }
                    call.run(c);
                }
                return null;
            });
            int backend = pid.get(30, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!exists(observer, "SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND NOT granted AND pid = " + backend)) {
                assertThat(running.isDone()).as("the call finished without waiting for the lock").isFalse();
                assertThat(System.nanoTime()).as("the call never waited for the advisory lock").isLessThan(deadline);
                Thread.sleep(20);
            }
            assertThat(running.isDone()).isFalse();
            whileHeld.run(observer);

            holder.commit();
            running.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @FunctionalInterface
    private interface SqlCall {
        void run(Connection c) throws SQLException;
    }

    @FunctionalInterface
    private interface SqlCheck {
        void run(Connection c) throws SQLException;
    }

    @Test
    @DisplayName("a connection in a transaction of its own is refused, and left as it was")
    void connectionInATransactionIsRefusedAndLeftAlone() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE clinic.scratch (id int)");
            c.setAutoCommit(false);
            s.execute("INSERT INTO clinic.scratch VALUES (1)");

            assertThatThrownBy(() -> publication(false, "id", "doctor_id", "starts_at").applyDatabase(c))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("auto-commit");

            assertThat(c.getAutoCommit()).isFalse();
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM clinic.scratch")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
            c.rollback();
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM clinic.scratch")) {
                rs.next();
                assertThat(rs.getInt(1)).isZero();
            }
            assertThat(exists(c, "SELECT 1 FROM pg_roles WHERE rolname = 'cdc_clinic'")).isFalse();
        }
    }

    @Test
    @DisplayName("a rollback that throws keeps the original error, with the rollback's error suppressed")
    void failedRollbackKeepsTheOriginalError() throws SQLException {
        Allowlist allowlist = new Allowlist(1, Map.of("nokey", new Allowlist.Table(List.of("id"), List.of(), Map.of())));
        try (Connection real = superuser()) {
            Connection broken = (Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if ("rollback".equals(method.getName())) {
                            throw new SQLException("rollback failed");
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });

            assertThatThrownBy(() -> new CdcPublication(allowlist, settings(PASSWORD), false).applyDatabase(broken))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("clinic.nokey")
                    .hasSuppressedException(new SQLException("rollback failed"));
        }
    }

    private static List<String> schemas(Connection c, String like) throws SQLException {
        List<String> names = new ArrayList<>();
        try (var ps = c.prepareStatement("SELECT nspname FROM pg_namespace WHERE nspname LIKE ?")) {
            ps.setString(1, like);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    private static void runAll(List<Callable<Void>> work) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(work.size());
        try {
            List<Future<Void>> futures = pool.invokeAll(work);
            for (Future<Void> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static CdcPublication publication(boolean tenancy, String... columns) {
        return new CdcPublication(allowlist(columns), settings(PASSWORD), tenancy);
    }

    private static Allowlist allowlist(String... columns) {
        return new Allowlist(1, Map.of("appointment", new Allowlist.Table(List.of(columns), List.of(), Map.of())));
    }

    private static CdcSettings settings(String password) {
        return new CdcSettings(true, "clinic", "clinic", "main", password, "attribute");
    }

    private static void appointmentTable(Statement s, String schema) throws SQLException {
        s.execute("CREATE TABLE " + schema + ".appointment (id uuid PRIMARY KEY, doctor_id uuid, reason text,"
                + " starts_at timestamptz)");
    }

    /** The contract's tenancy state of the heartbeat: row security on, tenant policy only. */
    private static void enableHeartbeatRowSecurity(Statement s) throws SQLException {
        s.execute("ALTER TABLE platform.cdc_heartbeat ENABLE ROW LEVEL SECURITY");
        s.execute("CREATE POLICY cdc_heartbeat_tenant ON platform.cdc_heartbeat"
                + " USING (current_setting('app.tenant', true) IN (tenant_id, '*'))");
    }

    private static List<String> publishedColumns(Connection c, String schema, String table) throws SQLException {
        try (var ps = c.prepareStatement("SELECT attnames FROM pg_publication_tables"
                + " WHERE pubname = ? AND schemaname = ? AND tablename = ?")) {
            ps.setString(1, PUBLICATION);
            ps.setString(2, schema);
            ps.setString(3, table);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("%s.%s is in the publication", schema, table).isTrue();
                List<String> names = new ArrayList<>();
                for (Object name : (Object[]) rs.getArray(1).getArray()) {
                    names.add(name.toString());
                }
                return names;
            }
        }
    }

    private static boolean exists(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next();
        }
    }

    private static Connection superuser() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Connection login(String password) throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "cdc_clinic", password);
    }
}
