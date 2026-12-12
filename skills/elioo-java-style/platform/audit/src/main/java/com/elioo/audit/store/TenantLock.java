package com.elioo.audit.store;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The lock one tenant's appends and quarantined records share with its removal (T§5.7):
 * {@code pg_advisory_xact_lock(hashtext('audit-tenant:' || slug))}, the same key {@code audit.remove_tenant_streams} takes
 * first. Held to the end of the caller's transaction. Once it is held, a new statement reads {@code audit.removed_tenant}
 * as of after any removal that held it: a record is either stored before the removal (and removed with the rest) or sees
 * the marker and is dropped. A record of no tenant never takes it.
 */
final class TenantLock {

    private static final String KEY_PREFIX = "audit-tenant:";

    private TenantLock() {
    }

    /**
     * Takes the tenant's lock in the caller's transaction, then reads the marker in a statement of its own (READ
     * COMMITTED: a statement started before the lock was granted could miss a removal that committed while it waited).
     *
     * @return true when the tenant was removed: its record must not be stored
     */
    static boolean lockAndCheckRemoved(JdbcClient db, String tenantId) {
        db.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtext(:key))) AS locked")
                .param("key", KEY_PREFIX + tenantId)
                .query(Integer.class)
                .single();
        return db.sql("SELECT EXISTS (SELECT 1 FROM audit.removed_tenant WHERE tenant_id = :tenant)")
                .param("tenant", tenantId)
                .query(Boolean.class)
                .single();
    }
}
