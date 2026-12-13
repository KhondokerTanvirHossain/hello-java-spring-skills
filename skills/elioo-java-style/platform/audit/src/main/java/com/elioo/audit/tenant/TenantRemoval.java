package com.elioo.audit.tenant;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;

/**
 * Removes a tenant's audit streams whole (T§5.7, R7), by calling {@code audit.remove_tenant_streams}: the owner's
 * SECURITY DEFINER function, the only way a row leaves before retention, which the runtime user may call only with
 * tenancy on (changeset grant-remove-tenant-function-with-tenancy). The call is one transaction. Each removed stream's
 * last head is kept in {@code audit.tenant_removal}, so a digest signed before the removal still verifies, and the
 * function itself writes the {@code TENANT_STREAMS_REMOVED} row of the {@code console} stream in that same transaction
 * (actor {@code db:<the database login>}, the tenant, the command id and each head): a removal never exists without its
 * row, whoever called it. A second removal of the same tenant removes nothing, returns the heads of the first and is
 * recorded too.
 */
@Slf4j
public class TenantRemoval {

    private final JdbcClient db;
    private final TransactionTemplate transaction;

    public TenantRemoval(JdbcClient db, PlatformTransactionManager transactionManager) {
        this.db = Objects.requireNonNull(db, "db");
        this.transaction = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
    }

    /** What a stream's chain ended at when it was removed. */
    public record RemovedHead(String stream, long lastSeq, String lastHash) {
    }

    /**
     * Removes every stream and row of {@code tenantId} and records what was removed, in one transaction.
     *
     * @return the removed heads, by stream
     * @throws org.springframework.dao.DataAccessException the function refused (not a slug), the runtime user may not
     *                                                     call it (tenancy off at the last migrate), or the database
     *                                                     failed; nothing was removed and nothing recorded
     */
    public List<RemovedHead> remove(String tenantId, UUID commandId) {
        List<RemovedHead> heads = transaction.execute(status -> new ArrayList<>(db
                .sql("SELECT stream, last_seq, last_hash FROM audit.remove_tenant_streams(:tenant, :command)")
                .param("tenant", tenantId)
                .param("command", commandId)
                .query((rs, rowNum) -> new RemovedHead(rs.getString("stream"), rs.getLong("last_seq"),
                        rs.getString("last_hash")))
                .list()));
        log.info("Tenant streams removed: tenant={} commandId={} streams={}", tenantId, commandId, heads.size());
        return List.copyOf(heads);
    }
}
