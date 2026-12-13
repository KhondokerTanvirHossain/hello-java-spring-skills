package com.elioo.audit.store;

/**
 * Which tenants the audit service has seen (R8): a slug with a stream of its own (an audited change, or a console row: a
 * tenant user's sign-in starts one), an activity record, or a removal marker. The service holds no list of tenants (the
 * registry does, and sends it only its commands), so what it has seen is what it knows. The console asks before the
 * platform-auditor's pick of a tenant is written anywhere: a slug never seen (a typo) is refused, and starts no
 * {@code <slug>/console} stream that no removal would ever take away.
 */
public interface KnownTenants {

    /** @return true when {@code slug} has a stream, an activity record or a removal marker */
    boolean contains(String slug);

    /** Every slug is known: for a console built without the database, or with tenancy off, which reads no tenant. */
    static KnownTenants any() {
        return slug -> true;
    }
}
