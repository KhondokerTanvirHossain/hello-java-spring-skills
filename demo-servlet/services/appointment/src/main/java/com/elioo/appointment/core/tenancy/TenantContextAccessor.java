package com.elioo.appointment.core.tenancy;

import com.elioo.appointment.core.security.TenantContext;

import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ThreadLocalAccessor;

/**
 * The servlet {@link TenantContext} as a context-propagation accessor (P51), registered with tenancy on: a
 * context-propagating executor (Spring's {@code ContextPropagatingTaskDecorator}, a {@code ContextSnapshot}) runs its task
 * in the tenant that submitted it, as Reactor does on the reactive stack, and restores the thread's own afterwards. A
 * plain executor still carries nothing, and work there runs with no tenant (fails closed).
 */
final class TenantContextAccessor implements ThreadLocalAccessor<String> {

    /** The context-propagation key; the reactive stack's {@code TenantContext.KEY}. */
    static final String KEY = "elioo.tenantId";

    /** Registers the accessor; a second registration replaces the first. */
    static void register() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(new TenantContextAccessor());
    }

    @Override
    public Object key() {
        return KEY;
    }

    @Override
    public String getValue() {
        return TenantContext.current().orElse(null);
    }

    @Override
    public void setValue(String value) {
        TenantContext.open(value);
    }

    @Override
    public void setValue() {
        TenantContext.open(null);
    }
}
