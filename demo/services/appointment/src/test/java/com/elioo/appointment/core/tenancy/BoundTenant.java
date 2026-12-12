package com.elioo.appointment.core.tenancy;

import com.elioo.appointment.core.security.TenantContext;

/**
 * The tenant bound on the test's thread, read through {@link TenantContext}'s public reader, for the tenancy tests
 * common to both stacks ({@code TenantRecordInterceptorTest}). On this stack {@link TenantContext#current()} is a
 * {@code Mono}; with no Reactor context it answers the thread's binding.
 */
final class BoundTenant {

    private BoundTenant() {
    }

    /** The tenant bound on this thread; null when none is. */
    static String onThisThread() {
        return TenantContext.current().block().orElse(null);
    }
}
