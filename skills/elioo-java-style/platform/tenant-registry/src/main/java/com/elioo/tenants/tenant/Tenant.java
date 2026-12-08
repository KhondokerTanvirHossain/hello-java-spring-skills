package com.elioo.tenants.tenant;

import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One tenant, as the registry keeps it (T§5.5). The event on {@code platform.tenant.v1} shows part of it
 * ({@link TenantJson}); the first admin and the API client's settings stay here.
 *
 * @param id                   the slug, immutable
 * @param name                 the display name
 * @param modes                how its callers prove who they are
 * @param identity             what names it at the identity provider, once created
 * @param hosts                the hosts it is reached at, the first the one the gateway shows
 * @param placements           per context: the database alias and schema of its data
 * @param status               where it is in its life
 * @param statusReason         why, when it is not the usual way in
 * @param plan                 free text
 * @param offboarding          what happens when it leaves
 * @param limits               its rate limit
 * @param firstAdmin           who its first admin is (realm and organization modes); never a password
 * @param apiClient            what its API client may do (api-client mode); never its secret
 * @param createdAt            when it was created
 * @param updatedAt            when it last changed
 * @param offboardingStartedAt when offboarding began, or null
 * @param handedOverAt         when the export was handed over, or null
 * @param removedAt            when its data and identity were removed, or null
 * @param version              the optimistic-lock counter, bumped by every write
 */
public record Tenant(String id, String name, Set<TenantMode> modes, Identity identity, List<String> hosts,
        Map<String, Placement> placements, TenantStatus status, String statusReason, String plan,
        OffboardingPolicy offboarding, Limits limits, FirstAdmin firstAdmin, ApiClient apiClient,
        Instant createdAt, Instant updatedAt, Instant offboardingStartedAt, Instant handedOverAt, Instant removedAt,
        long version) {

    public Tenant {
        modes = Collections.unmodifiableSet(EnumSet.copyOf(modes));
        hosts = List.copyOf(hosts);
        placements = Collections.unmodifiableMap(new LinkedHashMap<>(placements));
    }

    /** This tenant with another status, its reason, and the time offboarding began (null: not begun). */
    public Tenant withStatus(TenantStatus next, String reason, Instant offboardingStarted) {
        return new Tenant(id, name, modes, identity, hosts, placements, next, reason, plan, offboarding, limits, firstAdmin,
                apiClient, createdAt, updatedAt, offboardingStarted, handedOverAt, removedAt, version);
    }

    /** This tenant with the time its export was handed over. */
    public Tenant withHandedOverAt(Instant at) {
        return new Tenant(id, name, modes, identity, hosts, placements, status, statusReason, plan, offboarding, limits, firstAdmin,
                apiClient, createdAt, updatedAt, offboardingStartedAt, at, removedAt, version);
    }

    /** This tenant with the time its data and identity were removed. */
    public Tenant withRemovedAt(Instant at) {
        return new Tenant(id, name, modes, identity, hosts, placements, status, statusReason, plan, offboarding, limits, firstAdmin,
                apiClient, createdAt, updatedAt, offboardingStartedAt, handedOverAt, at, version);
    }

    /** This tenant with this identity at the identity provider. */
    public Tenant withIdentity(Identity newIdentity) {
        return new Tenant(id, name, modes, newIdentity, hosts, placements, status, statusReason, plan, offboarding, limits, firstAdmin,
                apiClient, createdAt, updatedAt, offboardingStartedAt, handedOverAt, removedAt, version);
    }

    /** This tenant with these plain settings and hosts. */
    public Tenant withSettings(String newName, String newPlan, Limits newLimits, OffboardingPolicy newOffboarding,
            List<String> newHosts) {
        return new Tenant(id, newName, modes, identity, newHosts, placements, status, statusReason, newPlan, newOffboarding,
                newLimits, firstAdmin, apiClient, createdAt, updatedAt, offboardingStartedAt, handedOverAt, removedAt, version);
    }

    /** This tenant with these placements. */
    public Tenant withPlacements(Map<String, Placement> newPlacements) {
        return new Tenant(id, name, modes, identity, hosts, newPlacements, status, statusReason, plan, offboarding, limits,
                firstAdmin, apiClient, createdAt, updatedAt, offboardingStartedAt, handedOverAt, removedAt, version);
    }

    /**
     * The first admin of a realm or organization tenant.
     *
     * @param username the sign-in name
     * @param email    the address
     */
    public record FirstAdmin(String username, String email) {
    }

    /**
     * The API client of an api-client tenant.
     *
     * @param auth    {@code client-secret} or {@code private-key-jwt}
     * @param jwksUrl where the tenant publishes its keys, with {@code private-key-jwt}
     */
    public record ApiClient(String auth, String jwksUrl) {
    }
}
