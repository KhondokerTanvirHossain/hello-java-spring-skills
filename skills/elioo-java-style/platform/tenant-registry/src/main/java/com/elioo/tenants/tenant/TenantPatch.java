package com.elioo.tenants.tenant;

import java.util.ArrayList;
import java.util.List;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;

/**
 * The change a platform admin asks for on a tenant (T§5.5): what is stated is changed, what is absent stays. The id,
 * the modes, the identity and the placements are not here: the first three never change, a placement has its own call.
 * Like {@link NewTenantRequest}, {@link #violations} names the rule and never a value.
 *
 * @param name              the display name
 * @param plan              free text
 * @param requestsPerSecond the rate limit
 * @param addHosts          custom hosts to add, realm mode only
 * @param removeHosts       custom hosts to remove; the default host {@code <id>.<baseDomain>} cannot go
 * @param offboarding       what is stated of the offboarding policy (refused once offboarding has begun)
 */
public record TenantPatch(String name, String plan, Integer requestsPerSecond, List<String> addHosts,
        List<String> removeHosts, NewTenantRequest.Offboarding offboarding) {

    private static final int NAME_MAX = 200;
    private static final int PLAN_MAX = 100;
    private static final int RATE_MAX = 100_000;

    /** The names of the fields this patch states, as the history keeps them. */
    public List<String> fields() {
        List<String> fields = new ArrayList<>();
        if (name != null) {
            fields.add("name");
        }
        if (plan != null) {
            fields.add("plan");
        }
        if (requestsPerSecond != null) {
            fields.add("requestsPerSecond");
        }
        if (hasHosts()) {
            fields.add("hosts");
        }
        if (offboarding != null) {
            fields.add("offboarding");
        }
        return fields;
    }

    private boolean hasHosts() {
        return (addHosts != null && !addHosts.isEmpty()) || (removeHosts != null && !removeHosts.isEmpty());
    }

    /** Every rule the patch breaks; empty when it breaks none. */
    public List<String> violations() {
        List<String> found = new ArrayList<>();
        if (fields().isEmpty()) {
            found.add("patch: states no field to change");
        }
        if (name != null && (name.isEmpty() || name.length() > NAME_MAX)) {
            found.add("name: must be 1 to 200 characters");
        }
        if (plan != null && plan.length() > PLAN_MAX) {
            found.add("plan: at most 100 characters");
        }
        if (requestsPerSecond != null && (requestsPerSecond < 1 || requestsPerSecond > RATE_MAX)) {
            found.add("requestsPerSecond: must be 1 to 100000");
        }
        checkHosts(found, addHosts, "addHosts");
        checkHosts(found, removeHosts, "removeHosts");
        NewTenantRequest.checkOffboarding(offboarding, found);
        return found;
    }

    private static void checkHosts(List<String> found, List<String> hosts, String field) {
        if (hosts == null) {
            return;
        }
        boolean invalid = hosts.stream().map(Hosts::normalize).anyMatch(host -> !Hosts.valid(host));
        if (invalid) {
            found.add(field + ": one is not a valid host name");
        }
    }

    /**
     * The tenant with this change; the patch must have no violation.
     *
     * @throws AppException {@code FIELD_INVALID}: hosts on a tenant without the realm mode, or the default host removed
     */
    public Tenant applyTo(Tenant tenant, RegistryProperties settings) {
        List<String> hosts = new ArrayList<>(tenant.hosts());
        if (hasHosts()) {
            if (!tenant.modes().contains(TenantMode.REALM)) {
                throw new AppException(ErrorCode.FIELD_INVALID, "hosts: only with the realm mode");
            }
            String defaultHost = Hosts.normalize(tenant.id() + "." + settings.baseDomain());
            if (removeHosts != null && removeHosts.stream().map(Hosts::normalize).anyMatch(defaultHost::equals)) {
                throw new AppException(ErrorCode.FIELD_INVALID, "hosts: the default host cannot be removed");
            }
            if (removeHosts != null) {
                removeHosts.stream().map(Hosts::normalize).forEach(hosts::remove);
            }
            if (addHosts != null) {
                for (String added : addHosts) {
                    String host = Hosts.normalize(added);
                    if (!hosts.contains(host)) {
                        hosts.add(host);
                    }
                }
            }
        }
        return tenant.withSettings(name != null ? name : tenant.name(), plan != null ? plan : tenant.plan(),
                requestsPerSecond != null ? new Limits(requestsPerSecond) : tenant.limits(),
                NewTenantRequest.merged(offboarding, tenant.offboarding()), hosts);
    }
}
