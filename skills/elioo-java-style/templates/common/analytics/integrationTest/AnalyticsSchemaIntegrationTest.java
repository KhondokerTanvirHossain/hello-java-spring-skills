package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * The analytics database's schema (P52, R11, R12) on a real Postgres, with plain JDBC and no Spring context.
 * The init script the compose stack runs creates the roles, then the changelog runs as {@code migrator_analytics},
 * the way a deploy does. A single-tenant database takes the context {@code single}; a second database takes
 * {@code tenancy}, which adds the tenant column and the row-level security.
 */
@Testcontainers
@DisplayName("Analytics schema")
class AnalyticsSchemaIntegrationTest {

    private static final String MASTER = "db/changelog/db.changelog-master.yaml";
    private static final Path INIT_SCRIPT = Path.of("src/test/resources/analytics/init-analytics.sql");
    private static final String COPY = "analytics/allowlists/{{source_service}}.v1.yaml";
    private static final String RAW_APPOINTMENT = "raw.{{source_context}}_appointment";
    private static final String SINGLE = "analytics";
    private static final String TENANCY = "analytics_tenancy";
    private static final String ROLLBACK = "analytics_rollback";
    /**
     * Each copied column's type in the source, as the source's {@code allowlist.lock} records it ({@code types:}).
     * FILL: copy them from the source's lock with the allowlist copy; a hashed column is {@code character(64)} here
     * whatever its type there.
     */
    private static final Map<String, String> SOURCE_TYPES = Map.ofEntries(
            Map.entry("appointment.id", "uuid"),
            Map.entry("appointment.doctor_id", "uuid"),
            Map.entry("appointment.patient_id", "uuid"),
            Map.entry("appointment.starts_at", "timestamp with time zone"),
            Map.entry("appointment.status", "character varying(16)"),
            Map.entry("appointment.created_at", "timestamp with time zone"),
            Map.entry("appointment.updated_at", "timestamp with time zone"),
            Map.entry("appointment.deleted_at", "timestamp with time zone"),
            Map.entry("doctor.id", "uuid"),
            Map.entry("doctor.specialty", "character varying(80)"),
            Map.entry("doctor.created_at", "timestamp with time zone"),
            Map.entry("doctor.updated_at", "timestamp with time zone"),
            Map.entry("doctor.deleted_at", "timestamp with time zone"));
    private static final Pattern VARCHAR = Pattern.compile("character varying\\((\\d+)\\)");

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName(SINGLE);

    @BeforeAll
    static void migrateEveryDatabase() throws Exception {
        for (String database : List.of(TENANCY, ROLLBACK)) {
            try (Connection c = connect("postgres", POSTGRES.getUsername(), POSTGRES.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("CREATE DATABASE " + database);
            }
        }
        for (String database : List.of(SINGLE, TENANCY, ROLLBACK)) {
            try (Connection c = connect(database, POSTGRES.getUsername(), POSTGRES.getPassword());
                 Statement s = c.createStatement()) {
                s.execute(Files.readString(INIT_SCRIPT));
            }
        }
        migrate(SINGLE, "single");
        migrate(TENANCY, "tenancy");
    }

    @Test
    @DisplayName("the database the init script sets up is owned by the migrator (R-8b)")
    void databaseIsOwnedByTheMigrator() throws Exception {
        for (String database : List.of(SINGLE, TENANCY, ROLLBACK)) {
            try (Connection c = connect(database, POSTGRES.getUsername(), POSTGRES.getPassword());
                 Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery("SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = current_database()")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).as("owner of " + database).isEqualTo("migrator_analytics");
            }
        }
    }

    @Test
    @DisplayName("every copied column has a raw column, with the ones the sink adds")
    void rawCoversEveryCopiedColumn() throws Exception {
        Map<String, Object> tables = map(copy().get("tables"));
        assertThat(tables).isNotEmpty();
        try (Connection c = connect(SINGLE, "migrator_analytics")) {
            for (Map.Entry<String, Object> table : tables.entrySet()) {
                Set<String> expected = new TreeSet<>(strings(map(table.getValue()).get("columns")));
                expected.addAll(List.of("__op", "__source_ts_ms", "__deleted", "__ingested_at"));
                assertThat(columns(c, "raw", "{{source_context}}_" + table.getKey()))
                        .as("raw.{{source_context}}_" + table.getKey()).containsAll(expected);
            }
            assertThat(columns(c, "raw", "{{source_context}}_cdc_heartbeat"))
                    .contains("id", "beat_at", "__op", "__source_ts_ms", "__deleted", "__ingested_at");
            assertThat(columnType(c, "raw", "{{source_context}}_appointment", "patient_id"))
                    .as("patient_id holds a keyed hash: 64 hex characters").isEqualTo("character(64)");
        }
    }

    @Test
    @DisplayName("every copied column's raw type holds whatever its source type holds: a narrower column would stop the sink")
    void rawTypesHoldTheSourceTypes() throws Exception {
        Map<String, Object> tables = map(copy().get("tables"));
        assertThat(tables).isNotEmpty();
        try (Connection c = connect(SINGLE, "migrator_analytics")) {
            for (Map.Entry<String, Object> table : tables.entrySet()) {
                Set<String> hashed = new TreeSet<>(strings(map(table.getValue()).get("hash")));
                for (String column : strings(map(table.getValue()).get("columns"))) {
                    String copied = table.getKey() + "." + column;
                    String raw = columnType(c, "raw", "{{source_context}}_" + table.getKey(), column);
                    if (hashed.contains(column)) {
                        assertThat(raw).as(copied + " holds a keyed hash: 64 hex characters").isEqualTo("character(64)");
                    } else {
                        assertThat(SOURCE_TYPES).as("the source type of " + copied).containsKey(copied);
                        assertHolds(copied, SOURCE_TYPES.get(copied), raw);
                    }
                }
            }
        }
    }

    /** The raw type is the source's, or for {@code character varying(n)} at least as long. */
    private static void assertHolds(String copied, String source, String raw) {
        Matcher sourceLength = VARCHAR.matcher(source);
        Matcher rawLength = VARCHAR.matcher(raw);
        if (sourceLength.matches() && rawLength.matches()) {
            assertThat(Integer.parseInt(rawLength.group(1))).as(copied + ": raw " + raw + ", source " + source)
                    .isGreaterThanOrEqualTo(Integer.parseInt(sourceLength.group(1)));
        } else {
            assertThat(raw).as(copied + ": raw " + raw + ", source " + source).isEqualTo(source);
        }
    }

    @Test
    @DisplayName("the app login owns no table in raw or report")
    void appLoginOwnsNothing() throws Exception {
        try (Connection c = connect(SINGLE, POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT schemaname || '.' || tablename || ':' || tableowner FROM pg_tables"
                     + " WHERE schemaname IN ('raw', 'report') ORDER BY 1")) {
            List<String> owned = new ArrayList<>();
            while (rs.next()) {
                owned.add(rs.getString(1));
            }
            assertThat(owned).as("tables in raw and report").isNotEmpty();
            assertThat(owned).noneMatch(entry -> entry.endsWith(":app_analytics"));
            assertThat(owned).filteredOn(entry -> entry.startsWith("raw.")).allMatch(entry -> entry.endsWith(":raw_owner"));
            assertThat(owned).filteredOn(entry -> entry.startsWith("report.")).allMatch(entry -> entry.endsWith(":migrator_analytics"));
        }
    }

    @Test
    @DisplayName("the app login can read and delete raw rows, but never insert or update them")
    void appCannotWriteRaw() throws Exception {
        try (Connection c = connect(SINGLE, "app_analytics"); Statement s = c.createStatement()) {
            s.execute("SELECT count(*) FROM " + RAW_APPOINTMENT);
            s.execute("DELETE FROM " + RAW_APPOINTMENT + " WHERE false");
            assertThatThrownBy(() -> s.execute("INSERT INTO " + RAW_APPOINTMENT + " (id) VALUES ('00000000-0000-7000-8000-0000000000c1')"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"))
                    .hasMessageContaining("permission denied for table");
            assertThatThrownBy(() -> s.execute("UPDATE " + RAW_APPOINTMENT + " SET status = 'X' WHERE false"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"))
                    .hasMessageContaining("permission denied for table");
        }
    }

    @Test
    @DisplayName("the app login cannot create a table in raw or in report")
    void appCannotCreateInRawOrReport() throws Exception {
        try (Connection c = connect(SINGLE, "app_analytics"); Statement s = c.createStatement()) {
            for (String schema : List.of("raw", "report")) {
                assertThatThrownBy(() -> s.execute("CREATE TABLE " + schema + ".x (id int)"))
                        .as("CREATE in " + schema)
                        .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"))
                        .hasMessageContaining("permission denied for schema " + schema);
            }
        }
    }

    @Test
    @DisplayName("the app login reaches the kit's own schema through the grants, and creates nothing there")
    void appUsesTheKitsTables() throws Exception {
        try (Connection c = connect(SINGLE, "app_analytics"); Statement s = c.createStatement()) {
            s.execute("DELETE FROM {{schema}}.idempotency_key WHERE false");
            assertThatThrownBy(() -> s.execute("CREATE TABLE {{schema}}.x (id int)"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
    }

    @Test
    @DisplayName("the sink cannot create a table in raw")
    void sinkCannotCreateInRaw() throws Exception {
        try (Connection c = connect(SINGLE, "sink_analytics"); Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.execute("CREATE TABLE raw.x (id int)"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"))
                    .hasMessageContaining("permission denied for schema raw");
        }
    }

    @Test
    @DisplayName("the sink can add a column to a raw table")
    void sinkCanAddAColumn() throws Exception {
        try (Connection c = connect(SINGLE, "sink_analytics"); Statement s = c.createStatement()) {
            s.execute("ALTER TABLE " + RAW_APPOINTMENT + " ADD COLUMN extra text");

            assertThat(columns(c, "raw", "{{source_context}}_appointment")).contains("extra");
            s.execute("ALTER TABLE " + RAW_APPOINTMENT + " DROP COLUMN extra");
        }
    }

    @Test
    @DisplayName("__ingested_at is set on insert and again on every update")
    void ingestedAtIsSetOnUpdate() throws Exception {
        String id = "00000000-0000-7000-8000-0000000000a1";
        try (Connection c = connect(SINGLE, "sink_analytics"); Statement s = c.createStatement()) {
            s.execute("INSERT INTO " + RAW_APPOINTMENT + " (id, status, __ingested_at) VALUES ('" + id + "', 'BOOKED', '2020-01-01T00:00:00Z')");
            long inserted = ingestedAgeSeconds(s, id);
            assertThat(inserted).as("a given __ingested_at is replaced by the trigger").isLessThan(60);

            s.execute("UPDATE " + RAW_APPOINTMENT + " SET __ingested_at = '2020-01-01T00:00:00Z' WHERE id = '" + id + "'");
            assertThat(ingestedAgeSeconds(s, id)).as("an update sets it again").isLessThan(60);

            s.execute("DELETE FROM " + RAW_APPOINTMENT + " WHERE id = '" + id + "'");
        }
    }

    @Test
    @DisplayName("with tenancy, every raw and report table has row-level security, forced")
    void everyTableHasForcedRowLevelSecurity() throws Exception {
        try (Connection c = connect(TENANCY, POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT n.nspname || '.' || r.relname, r.relrowsecurity, r.relforcerowsecurity"
                     + " FROM pg_class r JOIN pg_namespace n ON n.oid = r.relnamespace"
                     + " WHERE n.nspname IN ('raw', 'report') AND r.relkind = 'r' ORDER BY 1")) {
            List<String> tables = new ArrayList<>();
            List<String> unforced = new ArrayList<>();
            while (rs.next()) {
                tables.add(rs.getString(1));
                if (!rs.getBoolean(2) || !rs.getBoolean(3)) {
                    unforced.add(rs.getString(1));
                }
            }
            assertThat(tables).contains(
                    RAW_APPOINTMENT, "raw.{{source_context}}_cdc_heartbeat",
                    "report.appointments_per_doctor_day", "report.appointments_per_doctor_day_src", "report.refresh_state");
            assertThat(unforced).as("tables without ENABLE and FORCE ROW LEVEL SECURITY").isEmpty();
        }
    }

    @Test
    @DisplayName("a viewer of a dashed tenant slug sees only that tenant's rows")
    void dashedSlugViewerSeesOwnRows() throws Exception {
        seedTenants();
        try (Connection c = connect(TENANCY, "app_analytics"); Statement s = c.createStatement()) {
            assertThat(tenantsSeen(s, "north-east")).containsExactly("north-east");
            assertThat(tenantsSeen(s, "acme")).containsExactly("acme");
            assertThat(tenantsSeen(s, "")).as("a session without a tenant sees nothing").isEmpty();
            assertThat(tenantsSeen(s, "north")).as("a prefix is not the tenant").isEmpty();
        }
    }

    @Test
    @DisplayName("the all-tenants marker sees every tenant")
    void starSeesAllTenants() throws Exception {
        seedTenants();
        try (Connection c = connect(TENANCY, "app_analytics"); Statement s = c.createStatement()) {
            assertThat(tenantsSeen(s, "*")).containsExactly("acme", "north-east");
        }
    }

    @Test
    @DisplayName("every changeset rolls back: nothing of raw or report is left, and the changelog applies again")
    void everyChangesetRollsBack() throws Exception {
        migrate(ROLLBACK, "tenancy");
        long applied;
        try (Connection c = connect(ROLLBACK, "migrator_analytics"); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM databasechangelog")) {
            rs.next();
            applied = rs.getLong(1);
        }
        assertThat(applied).isPositive();

        try (Connection c = connect(ROLLBACK, "migrator_analytics");
             Liquibase liquibase = liquibase(c)) {
            liquibase.rollback((int) applied, new Contexts("tenancy"), new LabelExpression());
        }

        try (Connection c = connect(ROLLBACK, "migrator_analytics"); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM pg_namespace WHERE nspname IN ('raw', 'report')")) {
            rs.next();
            assertThat(rs.getLong(1)).as("schemas raw and report after a full rollback").isZero();
        }
        migrate(ROLLBACK, "tenancy");
    }

    /** Two tenants' appointments, written the way the sink writes them. */
    private static void seedTenants() throws SQLException {
        try (Connection c = connect(TENANCY, "sink_analytics")) {
            String sql = "INSERT INTO " + RAW_APPOINTMENT + " (tenant_id, id, status) VALUES (?, ?::uuid, 'BOOKED')"
                    + " ON CONFLICT (tenant_id, id) DO NOTHING";
            try (PreparedStatement insert = c.prepareStatement(sql)) {
                insert.setString(1, "north-east");
                insert.setString(2, "00000000-0000-7000-8000-0000000000b1");
                insert.executeUpdate();
                insert.setString(1, "acme");
                insert.setString(2, "00000000-0000-7000-8000-0000000000b2");
                insert.executeUpdate();
            }
        }
    }

    /** The distinct tenants a session sees, with {@code app.tenant} set the way the service sets it. */
    private static List<String> tenantsSeen(Statement s, String tenant) throws SQLException {
        s.execute("SELECT set_config('app.tenant', '" + tenant + "', false)");
        List<String> seen = new ArrayList<>();
        try (ResultSet rs = s.executeQuery("SELECT DISTINCT tenant_id FROM " + RAW_APPOINTMENT + " ORDER BY 1")) {
            while (rs.next()) {
                seen.add(rs.getString(1));
            }
        }
        return seen;
    }

    private static long ingestedAgeSeconds(Statement s, String id) throws SQLException {
        try (ResultSet rs = s.executeQuery("SELECT abs(extract(epoch FROM clock_timestamp() - __ingested_at))::bigint FROM "
                + RAW_APPOINTMENT + " WHERE id = '" + id + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Set<String> columns(Connection c, String schema, String table) throws SQLException {
        Set<String> names = new TreeSet<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT column_name FROM information_schema.columns WHERE table_schema = ? AND table_name = ?")) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    /** A column's type as Postgres writes it, such as {@code character(64)}. */
    private static String columnType(Connection c, String schema, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT format_type(a.atttypid, a.atttypmod) FROM pg_attribute a"
                + " WHERE a.attrelid = (quote_ident(?) || '.' || quote_ident(?))::regclass AND a.attname = ?")) {
            ps.setString(1, schema);
            ps.setString(2, table);
            ps.setString(3, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as(table + "." + column + " exists").isTrue();
                return rs.getString(1);
            }
        }
    }

    /** Runs the real changelog as the migrator on its own connection: closing Liquibase closes it. */
    private static void migrate(String database, String context) throws Exception {
        try (Connection c = connect(database, "migrator_analytics");
             Liquibase liquibase = liquibase(c)) {
            liquibase.update(new Contexts(context), new LabelExpression());
        }
    }

    private static Liquibase liquibase(Connection connection) throws Exception {
        Database db = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
        return new Liquibase(MASTER, new ClassLoaderResourceAccessor(), db);
    }

    /** A local login: its password is its name (init-analytics.sql). */
    private static Connection connect(String database, String login) throws SQLException {
        return connect(database, login, login);
    }

    private static Connection connect(String database, String login, String password) throws SQLException {
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + database;
        return DriverManager.getConnection(url, login, password);
    }

    private static Map<String, Object> copy() throws IOException {
        try (InputStream in = AnalyticsSchemaIntegrationTest.class.getClassLoader().getResourceAsStream(COPY)) {
            assertThat(in).as(COPY + " is on the classpath").isNotNull();
            return map(new Yaml(new SafeConstructor(new LoaderOptions())).load(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static List<String> strings(Object value) {
        List<String> names = new ArrayList<>();
        if (value instanceof List<?> list) {
            list.forEach(item -> names.add(String.valueOf(item)));
        }
        return names;
    }
}
