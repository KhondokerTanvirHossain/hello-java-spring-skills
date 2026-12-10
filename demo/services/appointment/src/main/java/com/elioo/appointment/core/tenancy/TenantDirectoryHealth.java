package com.elioo.appointment.core.tenancy;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * The {@code tenantRegistry} readiness indicator (P51): {@code OUT_OF_SERVICE} until the directory has been read to
 * the end of {@code platform.tenant.v1} once, then {@code UP}. It is part of the readiness group, so an instance
 * takes no traffic before it knows its tenants (R3: an unknown tenant is 503 in a service). The detail
 * {@code tenants} is the number of records held.
 */
public final class TenantDirectoryHealth implements HealthIndicator {

    private final TenantDirectory directory;

    public TenantDirectoryHealth(TenantDirectory directory) {
        this.directory = directory;
    }

    @Override
    public Health health() {
        Health.Builder builder = directory.caughtUp() ? Health.up() : Health.outOfService();
        return builder.withDetail("tenants", directory.all().size()).build();
    }
}
