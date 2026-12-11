package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.repository;

/**
 * The SQL that deletes a tenant's rows (P52, R19). Not a Spring Data repository: it speaks SQL through the
 * {@code JdbcClient}. The method opens its own transaction. No logging here.
 */
public interface TenantDataJdbcRepository {

    /**
     * In one transaction: binds {@code app.tenant} to the tenant (the first statement), takes the refresh's advisory
     * lock, lists the raw and report tables that have a {@code tenant_id} from {@code information_schema.columns}, and
     * deletes the tenant's rows from each.
     *
     * @return the rows deleted
     */
    int removeTenantRows(String slug);
}
