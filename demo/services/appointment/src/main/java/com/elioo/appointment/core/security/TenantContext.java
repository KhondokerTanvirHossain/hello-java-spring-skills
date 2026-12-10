package com.elioo.appointment.core.security;

import java.util.Optional;

import io.micrometer.context.ThreadLocalAccessor;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * The tenant the current request or job runs for (P51). On a request it lives in the Reactor
 * context under {@link #KEY} (bound by the tenant admission with {@link #with}); on a thread that
 * has no Reactor context (a listener thread, a job) it lives in a thread-local, bound with
 * {@link #open}. {@link #current()} reads the Reactor context first, then the thread-local, and
 * {@code block()} carries the thread-local into the context: {@link #accessor()} is registered
 * with the context-propagation registry ({@code core/logging/ContextPropagationConfig}). Nothing
 * here binds a tenant on its own; {@link CallerContextFilter} only logs.
 */
public final class TenantContext {

    /** The Reactor context key, and the context-propagation key, of the bound tenant. */
    public static final String KEY = "elioo.tenantId";

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private TenantContext() {
    }

    /** The tenant in the subscriber's Reactor context, else the one bound on the subscribing thread, else empty. */
    public static Mono<Optional<String>> current() {
        return Mono.deferContextual(context -> Mono.just(context.<String>getOrEmpty(KEY)
                .or(() -> Optional.ofNullable(CURRENT.get()))));
    }

    /** For {@code contextWrite}: binds the tenant for everything upstream of it. */
    public static Context with(String tenantId) {
        return tenantId == null ? Context.empty() : Context.of(KEY, tenantId);
    }

    /** Binds {@code tenantId} (null clears) on this thread until the scope is closed, which restores the outer value. */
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

    /** The thread-local as a context-propagation accessor, for {@code ContextPropagationConfig}. */
    public static ThreadLocalAccessor<String> accessor() {
        return new ThreadLocalAccessor<>() {
            @Override
            public Object key() {
                return KEY;
            }

            @Override
            public String getValue() {
                return CURRENT.get();
            }

            @Override
            public void setValue(String value) {
                set(value);
            }

            @Override
            public void setValue() {
                set(null);
            }
        };
    }

    /** A binding to close; {@code close} throws nothing. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
