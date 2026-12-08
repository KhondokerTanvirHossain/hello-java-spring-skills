package com.elioo.gateway.tenant;

import java.util.List;
import java.util.regex.Pattern;

/** The headers a caller may never use to name a tenant, and the one a client's service call may carry for a subject. */
public final class TenantHeaders {

    public static final String SUBJECT_REF = "X-Subject-Ref";
    public static final Pattern SUBJECT_REF_VALUE = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    /** Removed from every request, compared without regard to case. */
    public static final List<String> STRIPPED = List.of("X-Tenant", "X-Tenant-Id", "Tenant-Id", "tenantId",
            "X-Tenant-Code", "X-Organization", "X-Organization-Id", "X-Org-Id", SUBJECT_REF);

    private TenantHeaders() {
    }
}
