package com.elioo.gateway.tenant;

import java.time.Instant;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;

/**
 * What the gateway needs of one {@code platform.tenant.v1} record. Placements, plan, offboarding and the
 * display name are the services' and the registry's business; the gateway does not read them.
 */
public record TenantRecord(String id, Set<TenantMode> modes, Identity identity, List<String> hosts,
        TenantStatus status, OptionalInt requestsPerSecond, Instant updatedAt) {

    /** The identities that lead to this tenant: a realm, an organization id, API client ids. Each may be absent. */
    public record Identity(String realm, String organizationId, List<String> clientIds) {
    }
}
