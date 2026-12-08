package com.elioo.tenants.tenant;

/**
 * What happens after a change of a tenant's hosts has been stored: the identity provider learns the new origins. Runs
 * outside the change's transaction, because it is slow and talks to another system; it must not throw.
 */
@FunctionalInterface
public interface HostsChanged {

    /**
     * The tenant as stored, with its new hosts.
     *
     * @return null when the identity provider has the hosts, else what went wrong (described, without credentials)
     */
    String run(Tenant tenant);
}
