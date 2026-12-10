package com.elioo.audit.tenant;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.audit.console.ConsoleAuditor;

import lombok.extern.slf4j.Slf4j;

/**
 * Removes a tenant's audit streams whole (T§5.7, R7), by calling {@code audit.remove_tenant_streams}: the owner's
 * SECURITY DEFINER function, the only way a row leaves before retention. The call is one transaction. Each removed
 * stream's last head is kept in {@code audit.tenant_removal}, so a digest signed before the removal still verifies; the
 * heads are also written to the {@code console} stream, as a {@link ConsoleAuditor.Action#TENANT_STREAMS_REMOVED} row,
 * after that transaction committed. A second removal of the same tenant removes nothing and returns the heads of the first.
 */
@Slf4j
public class TenantRemoval {

    /** The actor of the console row: the registry's command, not a person. */
    static final String ACTOR = "system:tenant-registry";

    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final ConsoleAuditor auditor;

    public TenantRemoval(JdbcClient db, PlatformTransactionManager transactionManager, ConsoleAuditor auditor) {
        this.db = Objects.requireNonNull(db, "db");
        this.transaction = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.auditor = Objects.requireNonNull(auditor, "auditor");
    }

    /** What a stream's chain ended at when it was removed. */
    public record RemovedHead(String stream, long lastSeq, String lastHash) {
    }

    /**
     * Removes every stream and row of {@code tenantId} and records what was removed.
     *
     * @return the removed heads, by stream
     * @throws org.springframework.dao.DataAccessException the function refused (not a slug) or the database failed;
     *                                                     nothing was removed
     */
    public List<RemovedHead> remove(String tenantId, UUID commandId) {
        List<RemovedHead> heads = transaction.execute(status -> new ArrayList<>(db
                .sql("SELECT stream, last_seq, last_hash FROM audit.remove_tenant_streams(:tenant, :command)")
                .param("tenant", tenantId)
                .param("command", commandId)
                .query((rs, rowNum) -> new RemovedHead(rs.getString("stream"), rs.getLong("last_seq"),
                        rs.getString("last_hash")))
                .list()));
        Map<String, String> query = new LinkedHashMap<>();
        query.put("tenant", tenantId);
        query.put("commandId", commandId.toString());
        heads.forEach(head -> query.put("head:" + head.stream(), head.lastSeq() + ":" + head.lastHash()));
        auditor.record(ConsoleAuditor.Action.TENANT_STREAMS_REMOVED, ACTOR, List.of(), null, query);
        log.info("Tenant streams removed: tenant={} commandId={} streams={}", tenantId, commandId, heads.size());
        return List.copyOf(heads);
    }
}
