package com.elioo.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The schema as the migrate run mode leaves it (GUIDE §17): monthly partitions on the two big
 * tables, a default partition behind them, and the function that makes the next months.
 */
@DisplayName("The audit schema")
class SchemaIntegrationTest {

    private static final String[] PARTITIONED = {"audit_event", "activity_record"};

    private static List<String> partitionsOf(Connection connection, String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT child.relname FROM pg_inherits
                JOIN pg_class parent ON parent.oid = pg_inherits.inhparent
                JOIN pg_class child ON child.oid = pg_inherits.inhrelid
                JOIN pg_namespace ns ON ns.oid = parent.relnamespace
                WHERE ns.nspname = 'audit' AND parent.relname = ? ORDER BY child.relname
                """)) {
            statement.setString(1, table);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    private static String partitionName(String table, YearMonth month) {
        return "%s_y%04dm%02d".formatted(table, month.getYear(), month.getMonthValue());
    }

    private static Instant midMonth(YearMonth month) {
        return month.atDay(15).atTime(12, 0).toInstant(ZoneOffset.UTC);
    }

    @Test
    @DisplayName("the migration made this month and the next three, and a default partition, on both tables")
    void partitionsExistForFourMonths() throws Exception {
        YearMonth now = YearMonth.now(ZoneOffset.UTC);
        try (Connection connection = AuditDatabase.asOwner()) {
            for (String table : PARTITIONED) {
                List<String> expected = new ArrayList<>(List.of(table + "_default"));
                for (int i = 0; i < 4; i++) {
                    expected.add(partitionName(table, now.plusMonths(i)));
                }
                assertThat(partitionsOf(connection, table)).as(table).containsAll(expected);
            }
        }
    }

    @Test
    @DisplayName("a row outside every created month lands in the default partition")
    void outOfRangeRowLandsInDefault() throws Exception {
        Instant farAhead = midMonth(YearMonth.now(ZoneOffset.UTC).plusYears(2));
        try (Connection connection = AuditDatabase.asOwner()) {
            AuditRows.insertEvent(connection, "probe:0", 1, farAhead);
            AuditRows.insertActivity(connection, farAhead);
            try {
                assertThat(AuditRows.partitionsHolding(connection, "audit.audit_event"))
                        .containsExactly("audit.audit_event_default");
                assertThat(AuditRows.partitionsHolding(connection, "audit.activity_record"))
                        .containsExactly("audit.activity_record_default");
            } finally {
                try (Statement statement = connection.createStatement()) {
                    statement.executeUpdate("DELETE FROM audit.audit_event WHERE stream = 'probe:0'");
                    statement.executeUpdate("DELETE FROM audit.activity_record WHERE user_id = 'user-1'");
                }
            }
        }
    }

    @Test
    @DisplayName("a row in range lands in its month's partition")
    void inRangeRowLandsInItsMonth() throws Exception {
        YearMonth next = YearMonth.now(ZoneOffset.UTC).plusMonths(1);
        try (Connection connection = AuditDatabase.asOwner()) {
            AuditRows.insertEvent(connection, "probe:1", 1, midMonth(next));
            try {
                assertThat(AuditRows.partitionsHolding(connection, "audit.audit_event"))
                        .containsExactly("audit." + partitionName("audit_event", next));
            } finally {
                try (Statement statement = connection.createStatement()) {
                    statement.executeUpdate("DELETE FROM audit.audit_event WHERE stream = 'probe:1'");
                }
            }
        }
    }

    @Test
    @DisplayName("ensure_month_partitions moves a month's rows out of the default partition, and the default is empty of them")
    void ensureMovesRowsOutOfDefault() throws Exception {
        YearMonth sixAhead = YearMonth.now(ZoneOffset.UTC).plusMonths(6);
        String partition = partitionName("audit_event", sixAhead);
        try (Connection connection = AuditDatabase.asOwner()) {
            AuditRows.insertEvent(connection, "probe:2", 1, midMonth(sixAhead));
            AuditRows.insertEvent(connection, "probe:2", 2, midMonth(sixAhead.plusMonths(1)));
            try {
                assertThat(AuditRows.partitionsHolding(connection, "audit.audit_event"))
                        .containsExactly("audit.audit_event_default");

                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT audit.ensure_month_partitions('audit.audit_event', ?::date, 1)")) {
                    statement.setString(1, sixAhead.atDay(1).toString());
                    statement.execute();
                }

                assertThat(partitionsOf(connection, "audit_event")).contains(partition);
                assertThat(AuditRows.count(connection, "SELECT count(*) FROM audit.\"" + partition + "\""))
                        .as("rows moved into the new partition").isEqualTo(1);
                assertThat(AuditRows.count(connection,
                        "SELECT count(*) FROM audit.audit_event_default WHERE stream = 'probe:2' AND occurred_at < '"
                                + sixAhead.plusMonths(1).atDay(1) + "'"))
                        .as("rows of the month left in the default partition").isZero();
                assertThat(AuditRows.count(connection,
                        "SELECT count(*) FROM audit.audit_event WHERE stream = 'probe:2'"))
                        .as("no row lost; the next month's row stays in the default").isEqualTo(2);
            } finally {
                try (Statement statement = connection.createStatement()) {
                    statement.executeUpdate("DELETE FROM audit.audit_event WHERE stream = 'probe:2'");
                    statement.executeUpdate("DROP TABLE IF EXISTS audit.\"" + partition + "\"");
                }
            }
        }
    }

    @Test
    @DisplayName("ensure_month_partitions twice for the same month changes nothing")
    void ensureIsRepeatable() throws Exception {
        YearMonth month = YearMonth.now(ZoneOffset.UTC);
        try (Connection connection = AuditDatabase.asOwner()) {
            List<String> before = partitionsOf(connection, "activity_record");
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT audit.ensure_month_partitions('audit.activity_record', ?::date, 2)")) {
                statement.setString(1, month.atDay(1).toString());
                statement.execute();
                statement.execute();
            }
            assertThat(partitionsOf(connection, "activity_record")).isEqualTo(before);
        }
    }
}
