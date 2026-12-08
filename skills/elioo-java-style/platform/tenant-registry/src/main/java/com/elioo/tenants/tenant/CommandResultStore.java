package com.elioo.tenants.tenant;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

/** What the services answered to a tenant's commands (R4), read from {@code registry.command_result}. */
public class CommandResultStore {

    private final JdbcClient jdbc;

    public CommandResultStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The tenant's answers, oldest first. */
    public List<CommandResultRow> of(String tenantId) {
        return jdbc.sql("SELECT command_id, service, context, kind, status, location, sha256, bytes, error, reported_at"
                        + " FROM registry.command_result WHERE tenant_id = :tenant ORDER BY reported_at, command_id, service, context")
                .param("tenant", tenantId)
                .query((rs, row) -> new CommandResultRow(rs.getObject("command_id", UUID.class), rs.getString("service"),
                        rs.getString("context"), rs.getString("kind"), rs.getString("status"), rs.getString("location"),
                        rs.getString("sha256"), rs.getObject("bytes", Long.class), rs.getString("error"),
                        rs.getTimestamp("reported_at").toInstant()))
                .list();
    }
}
