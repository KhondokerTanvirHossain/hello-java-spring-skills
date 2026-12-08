package com.elioo.gateway.tenant;

import java.util.List;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

/** One route group of the tenancy settings: which paths (and hosts) are tenant routes, and how callers are told apart. */
public record RouteGroup(@NotBlank String name, TenantMode mode, boolean platform, boolean tenantHosts,
        List<String> hosts, @NotEmpty List<String> paths) {
}
