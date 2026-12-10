package com.elioo.audit.store;

/**
 * Which tenants were removed whole (T§5.7, R7): a slug with a row in {@code audit.removed_tenant}. A record for
 * such a tenant is dropped by the ingest, so a removed tenant's stream is never started again. This is the listener's
 * early look; the store looks again under the tenant's lock ({@link TenantLock}), which is what no removal can slip past.
 */
public interface RemovedTenants {

    /** @return true when {@code slug} was removed; a removal is never undone */
    boolean contains(String slug);

    /** No tenant is removed: for a listener built without the database. */
    static RemovedTenants none() {
        return slug -> false;
    }
}
