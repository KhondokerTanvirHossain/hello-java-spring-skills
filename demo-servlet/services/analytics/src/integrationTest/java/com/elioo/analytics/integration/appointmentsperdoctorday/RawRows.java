package com.elioo.analytics.integration.appointmentsperdoctorday;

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

    static final String APPOINTMENT = "raw.appointment_appointment";
    static final String HEARTBEAT = "raw.appointment_cdc_heartbeat";
    private static final String SINK = "sink_analytics";

    private final String jdbcUrl;
    private final String tenant;

    /** @param tenant the tenant the rows belong to; null for a database without tenancy */
    RawRows(String jdbcUrl, String tenant) {
        this.jdbcUrl = jdbcUrl;
        this.tenant = tenant;
    }

    /** The same writer for another tenant's rows. */
    RawRows forTenant(String other) {
        return new RawRows(jdbcUrl, other);
    }

    /** {@code tenant_id, } in a column list with tenancy, nothing without. */
    private String tenantColumn() {
        return tenant == null ? "" : "tenant_id, ";
    }

    /** One {@code ?, } for the tenant column's value. */
    private String tenantMark() {
        return tenant == null ? "" : "?, ";
    }

    /** {@code tenant_id, } of the conflict key. */
    private String key() {
        return tenant == null ? "id" : "tenant_id, id";
    }

    /** Binds the tenant, when there is one, as the first parameter; answers the index of the next. */
    private int bindTenant(PreparedStatement ps) throws SQLException {
        if (tenant == null) {
            return 1;
        }
        ps.setString(1, tenant);
        return 2;
    }

    /** A new appointment, or the same id changed (an update from the source: a reschedule, a cancel). */
    void appointment(UUID id, UUID doctorId, String status, Instant startsAt) {
        run("""
                INSERT INTO %s (%sid, doctor_id, starts_at, status, __op, __source_ts_ms)
                VALUES (%s?, ?, ?, ?, 'c', 0)
                ON CONFLICT (%s) DO UPDATE
                SET doctor_id = EXCLUDED.doctor_id, starts_at = EXCLUDED.starts_at, status = EXCLUDED.status,
                    deleted_at = NULL, __deleted = false, __op = 'u'
                """.formatted(APPOINTMENT, tenantColumn(), tenantMark(), key()), ps -> {
            int i = bindTenant(ps);
            ps.setObject(i, id);
            ps.setObject(i + 1, doctorId);
            ps.setTimestamp(i + 2, Timestamp.from(startsAt));
            ps.setString(i + 3, status);
        });
    }

    /**
     * A row that arrived with no doctor and no start time (the allowlist's columns are nullable in raw): an
     * appointment that would count, but has nowhere to count.
     */
    void appointmentWithoutDoctorOrStart(UUID id, String status) {
        run("""
                INSERT INTO %s (%sid, status, __op, __source_ts_ms)
                VALUES (%s?, ?, 'c', 0)
                """.formatted(APPOINTMENT, tenantColumn(), tenantMark()), ps -> {
            int i = bindTenant(ps);
            ps.setObject(i, id);
            ps.setString(i + 1, status);
        });
    }

    /** The source hard-deleted the row: the sink upserts the key and {@code __deleted}, nothing else changes (R1). */
    void hardDelete(UUID id) {
        run("UPDATE %s SET __deleted = true, __op = 'd' WHERE id = ?%s".formatted(APPOINTMENT,
                tenant == null ? "" : " AND tenant_id = ?"), ps -> {
            ps.setObject(1, id);
            if (tenant != null) {
                ps.setString(2, tenant);
            }
        });
    }

    /**
     * A row ingested at a given moment: the trigger that stamps {@code __ingested_at} is off for this one insert
     * ({@code sink_analytics} is a member of the table's owner, so it may disable it). Models a row that was written
     * earlier but reached the refresh late.
     */
    void appointmentIngestedAt(UUID id, UUID doctorId, String status, Instant startsAt, Instant ingestedAt) {
        String trigger = "appointment_appointment_touch_ingested_at";
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("ALTER TABLE " + APPOINTMENT + " DISABLE TRIGGER " + trigger);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + APPOINTMENT + " (" + tenantColumn()
                    + "id, doctor_id, starts_at, status, __op, __source_ts_ms, __ingested_at) VALUES (" + tenantMark()
                    + "?, ?, ?, ?, 'c', 0, ?)")) {
                int i = bindTenant(ps);
                ps.setObject(i, id);
                ps.setObject(i + 1, doctorId);
                ps.setTimestamp(i + 2, Timestamp.from(startsAt));
                ps.setString(i + 3, status);
                ps.setTimestamp(i + 4, Timestamp.from(ingestedAt));
                ps.executeUpdate();
            } finally {
                s.execute("ALTER TABLE " + APPOINTMENT + " ENABLE TRIGGER " + trigger);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not write a raw row", e);
        }
    }

    /** {@code count} confirmed appointments of one doctor, spread over the 30 days from {@code from}. */
    void manyAppointments(UUID doctorId, Instant from, int count) {
        run("""
                INSERT INTO %s (%sid, doctor_id, starts_at, status, __op, __source_ts_ms)
                SELECT %sgen_random_uuid(), ?, ?::timestamptz + (g %% 30) * interval '1 day', 'CONFIRMED', 'c', 0
                FROM generate_series(1, ?) AS g
                """.formatted(APPOINTMENT, tenantColumn(), tenantMark()), ps -> {
            int i = bindTenant(ps);
            ps.setObject(i, doctorId);
            ps.setTimestamp(i + 1, Timestamp.from(from));
            ps.setInt(i + 2, count);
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

    /** A new appointment written on {@code connection}, which the caller commits later (see {@link #openTransaction}). */
    void appointmentIn(Connection connection, UUID id, UUID doctorId, String status, Instant startsAt) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("INSERT INTO " + APPOINTMENT + " (" + tenantColumn()
                + "id, doctor_id, starts_at, status) VALUES (" + tenantMark() + "?, ?, ?, ?)")) {
            int i = bindTenant(ps);
            ps.setObject(i, id);
            ps.setObject(i + 1, doctorId);
            ps.setTimestamp(i + 2, Timestamp.from(startsAt));
            ps.setString(i + 3, status);
            ps.executeUpdate();
        }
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
