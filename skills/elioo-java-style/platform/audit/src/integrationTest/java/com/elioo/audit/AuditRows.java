package com.elioo.audit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Rows for the schema and grant tests, written with plain JDBC. */
final class AuditRows {

    static final String GENESIS = "0".repeat(64);

    private AuditRows() {
    }

    /** One audit_event row on {@code stream}; returns its audit id. */
    static UUID insertEvent(Connection connection, String stream, long seq, Instant occurredAt) throws SQLException {
        UUID auditId = UUID.randomUUID();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO audit.audit_event (seq, audit_id, service, service_version, entity_type, action, actor,
                    actor_type, occurred_at, received_at, stream, prev_hash, hash)
                VALUES (?, ?, 'appointment', '1.0.0', 'Booking', 'CREATED', 'user-1', 'USER', ?, ?, ?, ?, ?)
                """)) {
            statement.setLong(1, seq);
            statement.setObject(2, auditId);
            statement.setTimestamp(3, Timestamp.from(occurredAt));
            statement.setTimestamp(4, Timestamp.from(occurredAt));
            statement.setString(5, stream);
            statement.setString(6, GENESIS);
            statement.setString(7, "a".repeat(64));
            statement.executeUpdate();
        }
        return auditId;
    }

    /** One activity_record row; returns its id. */
    static UUID insertActivity(Connection connection, Instant occurredAt) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO audit.activity_record (id, occurred_at, received_at, user_id, method, route, status,
                    duration_ms, trace_id, client_ip, app_version, platform, gateway_instance)
                VALUES (?, ?, ?, 'user-1', 'GET', '/api/v1/appointment/patient/bookings/{id}', 200, 12, 'trace-1',
                    '10.0.0.7'::inet, '2.3.1', 'ios', 'gateway-0')
                """)) {
            statement.setObject(1, id);
            statement.setTimestamp(2, Timestamp.from(occurredAt));
            statement.setTimestamp(3, Timestamp.from(occurredAt));
            statement.executeUpdate();
        }
        return id;
    }

    /** The partition each stored row of the parent sits in, as {@code audit.<name>}-less table names. */
    static List<String> partitionsHolding(Connection connection, String parent) throws SQLException {
        List<String> names = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT DISTINCT tableoid::regclass::text FROM " + parent + " ORDER BY 1");
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    static long count(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
