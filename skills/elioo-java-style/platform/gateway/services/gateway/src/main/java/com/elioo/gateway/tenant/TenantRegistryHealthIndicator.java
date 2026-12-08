package com.elioo.gateway.tenant;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/** Ready once the registry topic has been read to the end once. Defined as the bean {@code tenantRegistry}. */
public class TenantRegistryHealthIndicator implements HealthIndicator {

    private final TenantDirectory directory;

    public TenantRegistryHealthIndicator(TenantDirectory directory) {
        this.directory = directory;
    }

    @Override
    public Health health() {
        if (!directory.caughtUp()) {
            return Health.outOfService().build();
        }
        return Health.up().withDetail("tenants", directory.size()).build();
    }
}
