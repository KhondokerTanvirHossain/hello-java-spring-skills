package com.elioo.tenants.tenant;

import java.util.Arrays;

/** How a tenant's callers prove who they are (contract: {@code realm}, {@code organization}, {@code api-client}). */
public enum TenantMode {

    REALM("realm"),
    ORGANIZATION("organization"),
    API_CLIENT("api-client");

    private final String json;

    TenantMode(String json) {
        this.json = json;
    }

    /** The mode's name on the wire and in the database. */
    public String json() {
        return json;
    }

    /**
     * The mode of this name.
     *
     * @throws IllegalArgumentException the name is not a mode
     */
    public static TenantMode of(String json) {
        return Arrays.stream(values()).filter(mode -> mode.json.equals(json)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("not a tenant mode"));
    }
}
