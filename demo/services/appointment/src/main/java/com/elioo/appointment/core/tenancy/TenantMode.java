package com.elioo.appointment.core.tenancy;

/** How a caller proves its tenant (contract): the token's {@code tenant_mode} claim, and a tenant's {@code modes}. */
public enum TenantMode {
    REALM("realm"), ORGANIZATION("organization"), API_CLIENT("api-client");

    private final String claim;

    TenantMode(String claim) {
        this.claim = claim;
    }

    /**
     * The mode a {@code tenant_mode} claim value names.
     *
     * @throws IllegalArgumentException the value is none of the three; the message never holds it
     */
    public static TenantMode of(String claim) {
        for (TenantMode mode : values()) {
            if (mode.claim.equals(claim)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Not a tenant mode: expected realm, organization or api-client");
    }

    /** The claim and JSON form: {@code realm}, {@code organization} or {@code api-client}. */
    public String claim() {
        return claim;
    }
}
