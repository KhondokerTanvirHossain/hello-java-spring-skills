package com.elioo.tenants.tenant;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

import com.elioo.tenants.messaging.CommandResult;

/** What the services answered to a tenant's commands (R4), in {@code registry.command_result}. */
public class CommandResultStore {

    private final JdbcClient jdbc;

    public CommandResultStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final String SELECT = "SELECT command_id, service, context, kind, status, location, sha256, bytes, error,"
            + " reported_at FROM registry.command_result";

    /** The tenant's answers, oldest first. */
    public List<CommandResultRow> of(String tenantId) {
        return jdbc.sql(SELECT + " WHERE tenant_id = :tenant ORDER BY reported_at, command_id, service, context")
                .param("tenant", tenantId).query(this::row).list();
    }

    /** The answers to one command, by service and context. */
    public List<CommandResultRow> ofCommand(UUID commandId) {
        return jdbc.sql(SELECT + " WHERE command_id = :command ORDER BY service, context")
                .param("command", commandId).query(this::row).list();
    }

    /**
     * Keeps an answer. For one (command, service, context) a stored {@code succeeded} answer is never replaced (a service
     * that is asked again can answer {@code failed} because it has done the work already); any other stored answer is
     * replaced by one that is not older than it, so the newest wins.
     *
     * @return true when the table changed
     */
    public boolean upsert(CommandResult result) {
        return jdbc.sql("INSERT INTO registry.command_result (command_id, service, context, tenant_id, kind, status, location,"
                        + " sha256, bytes, error, reported_at) VALUES (:command, :service, :context, :tenant, :kind, :status,"
                        + " :location, :sha256, :bytes, :error, :at)"
                        + " ON CONFLICT (command_id, service, context) DO UPDATE SET tenant_id = EXCLUDED.tenant_id,"
                        + " kind = EXCLUDED.kind, status = EXCLUDED.status, location = EXCLUDED.location,"
                        + " sha256 = EXCLUDED.sha256, bytes = EXCLUDED.bytes, error = EXCLUDED.error,"
                        + " reported_at = EXCLUDED.reported_at"
                        + " WHERE registry.command_result.status <> 'succeeded'"
                        + " AND registry.command_result.reported_at <= EXCLUDED.reported_at")
                .param("command", result.commandId()).param("service", result.service()).param("context", result.context())
                .param("tenant", result.tenantId()).param("kind", result.kind()).param("status", result.status())
                .param("location", result.location()).param("sha256", result.sha256()).param("bytes", result.bytes())
                .param("error", result.error()).param("at", Timestamp.from(result.at().truncatedTo(ChronoUnit.MICROS)))
                .update() > 0;
    }

    private CommandResultRow row(ResultSet rs, int n) throws SQLException {
        return new CommandResultRow(rs.getObject("command_id", UUID.class), rs.getString("service"), rs.getString("context"),
                rs.getString("kind"), rs.getString("status"), rs.getString("location"), rs.getString("sha256"),
                rs.getObject("bytes", Long.class), rs.getString("error"), rs.getTimestamp("reported_at").toInstant());
    }
}
