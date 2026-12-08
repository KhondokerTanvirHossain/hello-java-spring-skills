package com.elioo.audit.store;

import java.util.Objects;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * {@link RemovedTenants} read from {@code audit.tenant_removal}: one indexed read of the table's primary key
 * ({@code tenant_id} leads it) per question, with no cache, so a removal by any instance is seen on the very next
 * record and no stale answer lets a straggler start the removed tenant's stream again. The read is cheaper than the
 * head lock and the insert the record would otherwise cost, and the activity ingest asks once per tenant of a batch,
 * not once per record.
 */
public class JdbcRemovedTenants implements RemovedTenants {

    private final JdbcClient db;

    public JdbcRemovedTenants(JdbcClient db) {
        this.db = Objects.requireNonNull(db, "db");
    }

    @Override
    public boolean contains(String slug) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM audit.tenant_removal WHERE tenant_id = :tenant)")
                .param("tenant", slug)
                .query(Boolean.class)
                .single();
    }
}
