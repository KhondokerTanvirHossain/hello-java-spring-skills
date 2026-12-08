package {{root}}.integration.{{feature}};

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Writes raw rows the way the Debezium sink does (P52): through the {@code sink_analytics} login, one
 * autocommitted statement at a time, with the {@code raw.touch_ingested_at()} trigger stamping
 * {@code __ingested_at}. The service's own login ({@code app_analytics}) can never write a raw row.
 */
final class RawRows {

    static final String APPOINTMENT = "raw.{{source_context}}_appointment";
    static final String HEARTBEAT = "raw.{{source_context}}_cdc_heartbeat";
    private static final String SINK = "sink_analytics";

    private final String jdbcUrl;

    RawRows(String jdbcUrl) {
        this.jdbcUrl = jdbcUrl;
    }

    /** A new appointment, or the same id changed (an update from the source: a reschedule, a cancel). */
    void appointment(UUID id, UUID doctorId, String status, Instant startsAt) {
        run("""
                INSERT INTO %s (id, doctor_id, starts_at, status, __op, __source_ts_ms)
                VALUES (?, ?, ?, ?, 'c', 0)
                ON CONFLICT (id) DO UPDATE
                SET doctor_id = EXCLUDED.doctor_id, starts_at = EXCLUDED.starts_at, status = EXCLUDED.status,
                    deleted_at = NULL, __deleted = false, __op = 'u'
                """.formatted(APPOINTMENT), ps -> {
            ps.setObject(1, id);
            ps.setObject(2, doctorId);
            ps.setTimestamp(3, Timestamp.from(startsAt));
            ps.setString(4, status);
        });
    }

    /** The source hard-deleted the row: the sink upserts the key and {@code __deleted}, nothing else changes (R1). */
    void hardDelete(UUID id) {
        run("UPDATE %s SET __deleted = true, __op = 'd' WHERE id = ?".formatted(APPOINTMENT), ps -> ps.setObject(1, id));
    }

    /**
     * A row ingested at a given moment: the trigger that stamps {@code __ingested_at} is off for this one insert
     * ({@code sink_analytics} is a member of the table's owner, so it may disable it). Models a row that was written
     * earlier but reached the refresh late.
     */
    void appointmentIngestedAt(UUID id, UUID doctorId, String status, Instant startsAt, Instant ingestedAt) {
        String trigger = "{{source_context}}_appointment_touch_ingested_at";
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("ALTER TABLE " + APPOINTMENT + " DISABLE TRIGGER " + trigger);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + APPOINTMENT
                    + " (id, doctor_id, starts_at, status, __op, __source_ts_ms, __ingested_at) VALUES (?, ?, ?, ?, 'c', 0, ?)")) {
                ps.setObject(1, id);
                ps.setObject(2, doctorId);
                ps.setTimestamp(3, Timestamp.from(startsAt));
                ps.setString(4, status);
                ps.setTimestamp(5, Timestamp.from(ingestedAt));
                ps.executeUpdate();
            } finally {
                s.execute("ALTER TABLE " + APPOINTMENT + " ENABLE TRIGGER " + trigger);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not write a raw row", e);
        }
    }

    /** A row the report cannot count: a counting status with no doctor, which the report's NOT NULL columns refuse. */
    void appointmentWithoutDoctor(UUID id, Instant startsAt) {
        run("INSERT INTO %s (id, starts_at, status, __op, __source_ts_ms) VALUES (?, ?, 'CONFIRMED', 'c', 0)"
                .formatted(APPOINTMENT), ps -> {
            ps.setObject(1, id);
            ps.setTimestamp(2, Timestamp.from(startsAt));
        });
    }

    /** {@code count} confirmed appointments of one doctor, spread over the 30 days from {@code from}. */
    void manyAppointments(UUID doctorId, Instant from, int count) {
        run("""
                INSERT INTO %s (id, doctor_id, starts_at, status, __op, __source_ts_ms)
                SELECT gen_random_uuid(), ?, ?::timestamptz + (g %% 30) * interval '1 day', 'CONFIRMED', 'c', 0
                FROM generate_series(1, ?) AS g
                """.formatted(APPOINTMENT), ps -> {
            ps.setObject(1, doctorId);
            ps.setTimestamp(2, Timestamp.from(from));
            ps.setInt(3, count);
        });
    }

    /** The pipeline's heartbeat row of one source database, last beaten at {@code beatAt}. */
    void heartbeat(String database, Instant beatAt) {
        run("""
                INSERT INTO %s (id, beat_at, __op, __source_ts_ms) VALUES (?, ?, 'u', 0)
                ON CONFLICT (id) DO UPDATE SET beat_at = EXCLUDED.beat_at
                """.formatted(HEARTBEAT), ps -> {
            ps.setString(1, database);
            ps.setTimestamp(2, Timestamp.from(beatAt));
        });
    }

    /** Starts a write the caller commits later: models a transaction the sink has open while the refresh runs. */
    Connection openTransaction() throws SQLException {
        Connection c = connect();
        c.setAutoCommit(false);
        return c;
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(jdbcUrl, SINK, SINK);
    }

    private void run(String sql, Binder binder) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(sql)) {
            binder.bind(ps);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("could not write a raw row", e);
        }
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement ps) throws SQLException;
    }
}
