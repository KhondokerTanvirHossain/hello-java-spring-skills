package com.elioo.tenants.identity;

import java.util.List;

/**
 * One run of the Keycloak overlay for one realm.
 *
 * @param realm          the realm the overlay sets up ({@code KC_REALM})
 * @param tenancy        {@code tenant-realm} or {@code shared-realm}
 * @param tenantId       the tenant's slug ({@code TENANT_ID}); null when the run is the shared realm's own
 * @param createRealm    {@code --create-realm}: create the realm when it is missing (tenant-realm only)
 * @param apiClientSlug  {@code --api-client <slug>}: also ensure the client {@code api-<slug>}; null for none
 * @param apiClientRoles the realm roles of the API client's service account; null takes the registry's setting
 * @param apiClientAuth  {@code client-secret} or {@code private-key-jwt}; null is {@code client-secret}
 * @param jwksUrl        where the tenant publishes its keys, with {@code private-key-jwt}
 * @param gatewayOrigins the origins the gateway is reached at for this tenant: {@code keycloak.gateway-origin} with
 *                       {@code {host}} replaced by each of the tenant's hosts
 */
public record OverlayRequest(String realm, String tenancy, String tenantId, boolean createRealm, String apiClientSlug,
        List<String> apiClientRoles, String apiClientAuth, String jwksUrl, List<String> gatewayOrigins) {

    public OverlayRequest {
        gatewayOrigins = gatewayOrigins == null ? List.of() : List.copyOf(gatewayOrigins);
    }
}
