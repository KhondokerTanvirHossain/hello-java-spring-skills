package com.elioo.appointment.core.tenancy;

/**
 * The SQL that opens a tenant transaction (P51, contract): the schema and the role of the tenant and the service's
 * context, and the tenant's name for the database's own use (row-level policies, defaults). The stack's transaction
 * manager runs it first in every transaction that has a tenant.
 */
public final class TenantSql {

    private TenantSql() {
    }

    /**
     * The contract's three statements, joined with {@code "; "}, for a slug already checked against
     * {@code Caller.TENANT_SLUG}: {@code SET LOCAL search_path TO t_<slug>, ref; SET LOCAL ROLE t_<slug>__<context>_rw|_ro;
     * SET LOCAL app.tenant = '<slug>'}. The names go through {@link TenantNames}, which refuses a slug or a context
     * outside the contract's forms, so nothing else is ever put into the SQL. {@code app.tenant} holds the slug itself,
     * dashes kept.
     */
    public static String firstStatements(String slug, String context, boolean readOnly) {
        String schema = TenantNames.schema(slug);
        String role = TenantNames.role(slug, context, readOnly);
        return "SET LOCAL search_path TO " + schema + ", ref; SET LOCAL ROLE " + role + "; SET LOCAL app.tenant = '" + slug + "'";
    }
}
