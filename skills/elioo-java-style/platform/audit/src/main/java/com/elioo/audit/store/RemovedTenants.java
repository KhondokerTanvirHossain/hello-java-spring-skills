package com.elioo.audit.store;

/**
 * Which tenants were removed whole (T§5.7, R7): a slug with a row in {@code audit.tenant_removal}. A record for
 * such a tenant is dropped by the ingest, so a removed tenant's stream is never started again.
 */
public interface RemovedTenants {

    /** @return true when {@code slug} was removed; a removal is never undone */
    boolean contains(String slug);

    /** No tenant is removed: for a listener built without the database. */
    static RemovedTenants none() {
        return slug -> false;
    }
}
