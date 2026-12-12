package com.elioo.audit.adapter.in.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The one definition of {@code audit.removed-tenant.dropped}: records dropped because their tenant was removed whole.
 * {@link AuditEventListener}, {@link ActivityListener} and {@link RecordQuarantine} each count into it; Micrometer
 * hands every one of them the same counter.
 */
final class RemovedTenantDrops {

    static final String NAME = "audit.removed-tenant.dropped";

    private RemovedTenantDrops() {
    }

    /** The counter, registered once in {@code registry} and shared after that. */
    static Counter counter(MeterRegistry registry) {
        return Counter.builder(NAME).description("Records dropped because their tenant was removed whole")
                .register(registry);
    }
}
