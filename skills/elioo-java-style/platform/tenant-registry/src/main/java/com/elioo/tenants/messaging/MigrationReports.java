package com.elioo.tenants.messaging;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The latest report of each (tenant, service, context), in {@code registry.migration_report} (R3). A report replaces the
 * stored one only when its {@code at} is newer, so a late or repeated report changes nothing. The {@code at} that is
 * stored and compared is never later than the moment the registry received the report: a migrator whose clock is ahead
 * cannot keep a stamp from the future that would outlast every later attempt and report.
 */
public class MigrationReports {

    private final JdbcClient jdbc;

    public MigrationReports(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Keeps the report when it is the first of its (tenant, service, context) or newer than the stored one, with its
     * {@code at} clamped to {@code receivedAt}.
     *
     * @return true when the table changed
     */
    public boolean upsert(MigrationReport report, Instant receivedAt) {
        Instant at = report.at().isAfter(receivedAt) ? receivedAt : report.at();
        return jdbc.sql("INSERT INTO registry.migration_report (tenant_id, service, context, status, error, reported_at, received_at)"
                        + " VALUES (:tenant, :service, :context, :status, :error, :at, :received)"
                        + " ON CONFLICT (tenant_id, service, context) DO UPDATE SET status = EXCLUDED.status,"
                        + " error = EXCLUDED.error, reported_at = EXCLUDED.reported_at, received_at = EXCLUDED.received_at"
                        + " WHERE registry.migration_report.reported_at < EXCLUDED.reported_at")
                .param("tenant", report.tenantId()).param("service", report.service()).param("context", report.context())
                .param("status", report.status()).param("error", report.error())
                .param("at", Timestamp.from(at.truncatedTo(ChronoUnit.MICROS)))
                .param("received", Timestamp.from(receivedAt.truncatedTo(ChronoUnit.MICROS)))
                .update() > 0;
    }

    /**
     * A stored report and when the registry received it.
     *
     * @param report     the report, its {@code at} as stored (clamped)
     * @param receivedAt when the registry stored it, on the registry's own clock
     */
    public record Stored(MigrationReport report, Instant receivedAt) {
    }

    /** The stored reports of the tenant. */
    public List<MigrationReport> of(String tenantId) {
        return stored(tenantId).stream().map(Stored::report).toList();
    }

    /** The stored reports of the tenant, each with the moment it was received. */
    public List<Stored> stored(String tenantId) {
        return jdbc.sql("SELECT tenant_id, service, context, status, error, reported_at, received_at FROM registry.migration_report"
                        + " WHERE tenant_id = :tenant ORDER BY service, context")
                .param("tenant", tenantId)
                .query((rs, row) -> new Stored(new MigrationReport(rs.getString("tenant_id"), rs.getString("service"),
                        rs.getString("context"), rs.getString("status"), rs.getString("error"),
                        rs.getTimestamp("reported_at").toInstant()), rs.getTimestamp("received_at").toInstant()))
                .list();
    }
}
