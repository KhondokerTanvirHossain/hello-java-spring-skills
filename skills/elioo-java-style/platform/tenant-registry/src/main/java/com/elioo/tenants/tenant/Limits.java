package com.elioo.tenants.tenant;

/** What the gateway holds a tenant to. */
public record Limits(int requestsPerSecond) {
}
