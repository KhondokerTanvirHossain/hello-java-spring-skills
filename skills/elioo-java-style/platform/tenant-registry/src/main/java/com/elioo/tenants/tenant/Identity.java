package com.elioo.tenants.tenant;

import java.util.List;

/**
 * The names that identify a tenant at the identity provider (I6): the realm ({@code t-<slug>}) or null, Keycloak's
 * organization id or null, and the API client ids ({@code api-<slug>}) or none.
 */
public record Identity(String realm, String organizationId, List<String> clientIds) {

    public Identity {
        clientIds = clientIds == null ? List.of() : List.copyOf(clientIds);
    }
}
