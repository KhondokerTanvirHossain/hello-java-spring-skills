package com.elioo.appointment.core.security;

import java.util.Optional;

/**
 * The tenant the current request or job runs for (P51), on this thread. It is bound by the
 * tenant admission (never by {@link CallerContextFilter}, which only logs) and read by whatever
 * must act inside the tenant: the transaction manager, the Kafka headers, the flag check.
 * {@link #open} returns a scope for try-with-resources; closing it puts the outer value back, so
 * nested opens and a pooled thread never leak a tenant to the next request.
 */
public final class TenantContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private TenantContext() {
    }

    /** The tenant bound on this thread, if any. */
    public static Optional<String> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /** Binds {@code tenantId} (null clears) until the returned scope is closed, which restores the outer value. */
    public static Scope open(String tenantId) {
        String outer = CURRENT.get();
        set(tenantId);
        return () -> set(outer);
    }

    private static void set(String tenantId) {
        if (tenantId == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(tenantId);
        }
    }

    /** A binding to close; {@code close} throws nothing. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
