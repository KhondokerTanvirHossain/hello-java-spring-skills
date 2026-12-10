package com.elioo.appointment.core.messaging;

import java.util.List;

/**
 * The tenants a republish runs for (P51), one after another, each bound as the current tenant while its entities are
 * written: the tenancy layer declares it, and a service without one republishes once, with no tenant
 * ({@code RepublishRunner}).
 */
public interface RepublishTenants {

    /**
     * The tenants' slugs, in a fixed order, once the tenant directory has been read.
     *
     * @throws IllegalStateException the directory was not read in time: the republish fails
     */
    List<String> tenants();
}
