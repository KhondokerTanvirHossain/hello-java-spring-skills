package com.elioo.tenants.tenant;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

import com.elioo.tenants.messaging.CommandResult;

/**
 * The registry's tenant commands ({@code registry.tenant_command}) and what the services answered to them (R4), in
 * {@code registry.command_result}. An answer is bound to its command: {@link #upsert} keeps it only when the command was
 * sent about the answer's tenant and of the answer's kind, so an answer naming another tenant can neither settle the
 * command nor show on the other tenant's page.
 */
public class CommandResultStore {

    /**
     * A command the registry sent.
     *
     * @param tenantId the tenant it is about
     * @param kind     {@code export} or {@code remove-audit}
     */
    public record SentCommand(String tenantId, String kind) {
    }

    private final JdbcClient jdbc;

    public CommandResultStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final String SELECT = "SELECT command_id, service, context, kind, status, location, sha256, bytes, error,"
            + " reported_at FROM registry.command_result";

    /** Keeps a command the registry is sending, in the transaction that writes it to the outbox. */
    public void recordCommand(UUID commandId, String tenantId, String kind, Instant sentAt) {
        jdbc.sql("INSERT INTO registry.tenant_command (command_id, tenant_id, kind, sent_at) VALUES (:command, :tenant, :kind, :at)")
                .param("command", commandId).param("tenant", tenantId).param("kind", kind)
                .param("at", Timestamp.from(sentAt.truncatedTo(ChronoUnit.MICROS)))
                .update();
    }

    /** The command of this id, or empty when the registry never sent it. */
    public Optional<SentCommand> command(UUID commandId) {
        return jdbc.sql("SELECT tenant_id, kind FROM registry.tenant_command WHERE command_id = :command")
                .param("command", commandId)
                .query((rs, row) -> new SentCommand(rs.getString("tenant_id"), rs.getString("kind")))
                .optional();
    }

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
     * replaced by one that is not older than it, so the newest wins. Nothing is kept unless the registry sent the command
     * about the answer's tenant and of its kind: the caller refuses such an answer first ({@link #command}), and the
     * statement itself inserts nothing for it.
     *
     * @return true when the table changed
     */
    public boolean upsert(CommandResult result) {
        return jdbc.sql("INSERT INTO registry.command_result (command_id, service, context, tenant_id, kind, status, location,"
                        + " sha256, bytes, error, reported_at) SELECT c.command_id, CAST(:service AS text), CAST(:context AS text),"
                        + " c.tenant_id, c.kind, CAST(:status AS text), CAST(:location AS text), CAST(:sha256 AS text),"
                        + " CAST(:bytes AS bigint), CAST(:error AS text), CAST(:at AS timestamptz) FROM registry.tenant_command c"
                        + " WHERE c.command_id = :command AND c.tenant_id = :tenant AND c.kind = :kind"
                        + " ON CONFLICT (command_id, service, context) DO UPDATE SET status = EXCLUDED.status, location = EXCLUDED.location,"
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
