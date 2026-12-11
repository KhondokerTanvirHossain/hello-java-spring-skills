package com.elioo.appointment.core.security;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * A verified JWT that also names a tenant (P51): the {@code tenant_id} and {@code tenant_mode}
 * claims, read from the token the issuer signed and nowhere else. A claim that is no slug is no
 * tenant, never an exception: the request then has none, and a tenant route refuses it later.
 */
public final class TenantJwtAuthenticationToken extends JwtAuthenticationToken {

    public static final String TENANT_CLAIM = "tenant_id";
    public static final String MODE_CLAIM = "tenant_mode";
    public static final String API_CLIENT = "api-client";

    private final String tenantId;
    private final String tenantMode;

    /** Copies the verified token's jwt, authorities, name and details. */
    public TenantJwtAuthenticationToken(JwtAuthenticationToken verified) {
        super(verified.getToken(), verified.getAuthorities(), verified.getName());
        setDetails(verified.getDetails());
        Object tenant = verified.getToken().getClaims().get(TENANT_CLAIM);
        this.tenantId = tenant instanceof String slug && Caller.TENANT_SLUG.matcher(slug).matches() ? slug : null;
        Object mode = verified.getToken().getClaims().get(MODE_CLAIM);
        this.tenantMode = mode instanceof String raw ? raw : null;
    }

    /** The tenant the token names, or {@code null} when it names none or the claim is not a slug. */
    public String tenantId() {
        return tenantId;
    }

    /** The raw {@code tenant_mode} claim, or {@code null}. */
    public String tenantMode() {
        return tenantMode;
    }
}
