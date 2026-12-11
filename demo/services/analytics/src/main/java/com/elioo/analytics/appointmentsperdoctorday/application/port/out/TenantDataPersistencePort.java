package com.elioo.analytics.appointmentsperdoctorday.application.port.out;

import reactor.core.publisher.Mono;

/**
 * Storage of a tenant's rows in the analytics database (GUIDE §9, P52), for their removal. Speaks no database types.
 */
public interface TenantDataPersistencePort {

    /**
     * Deletes the tenant's rows from every raw and report table that has a {@code tenant_id}, in one transaction whose
     * first statement binds {@code app.tenant} to the tenant, so row-level security bounds what the deletes can reach (R19).
     *
     * @return the rows deleted
     */
    Mono<Integer> removeTenantRows(String slug);
}
