package com.elioo.tenants.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.elioo.tenants.tenant.Identity;
import com.elioo.tenants.tenant.Limits;
import com.elioo.tenants.tenant.OffboardingPolicy;
import com.elioo.tenants.tenant.Placement;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantMode;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A tenant as the API shows it: the contract's fields, and the registry's own (name, why it is in its status, when it
 * was created and last changed, where offboarding stands). The first admin's and the API client's settings stay out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TenantView(String id, String name, List<String> modes, Identity identity, List<String> hosts,
        Map<String, Placement> placements, String status, String statusReason, String plan, OffboardingView offboarding,
        Limits limits, Instant createdAt, Instant updatedAt, Instant offboardingStartedAt, Instant handedOverAt,
        Instant removedAt, long version) {

    /** The offboarding policy, the audit retention as {@code with-data} or a period. */
    public record OffboardingView(boolean exportRequired, int graceDays, int dataRetentionDays, String auditRetention) {

        static OffboardingView of(OffboardingPolicy policy) {
            return new OffboardingView(policy.exportRequired(), policy.graceDays(), policy.dataRetentionDays(),
                    policy.auditRetention().json());
        }
    }

    public static TenantView of(Tenant tenant) {
        return new TenantView(tenant.id(), tenant.name(), tenant.modes().stream().map(TenantMode::json).toList(),
                tenant.identity(), tenant.hosts(), tenant.placements(), tenant.status().json(), tenant.statusReason(),
                tenant.plan(), OffboardingView.of(tenant.offboarding()), tenant.limits(), tenant.createdAt(),
                tenant.updatedAt(), tenant.offboardingStartedAt(), tenant.handedOverAt(), tenant.removedAt(), tenant.version());
    }
}
