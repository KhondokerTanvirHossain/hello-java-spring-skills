package com.elioo.analytics.appointmentsperdoctorday.application.port.in;

import reactor.core.publisher.Mono;

/**
 * Removes a removed tenant's rows from the analytics database (P52, R19). Present only in a service with tenancy.
 */
public interface RemoveTenantDataUseCase {

    /**
     * Deletes every row of the tenant from every raw and report table, in one transaction. Asking again, or for a tenant
     * with no rows, deletes nothing and succeeds: the registry's topic can be read again.
     *
     * @param slug the tenant's id
     * @return the rows deleted
     */
    Mono<Integer> remove(String slug);
}
