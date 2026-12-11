package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.support.ContextPropagatingTaskDecorator;

import com.elioo.appointment.core.security.TenantContext;

/**
 * The servlet {@link TenantContext} is a context-propagation accessor with tenancy on (P51), as the reactive one is: a
 * context-propagating executor ({@link ContextPropagatingTaskDecorator}, an MVC async dispatch) runs the task in the
 * tenant that submitted it, and leaves no tenant on its thread afterwards.
 */
@DisplayName("TenantContext across threads (servlet)")
class TenantContextAccessorTest {

    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    private Optional<String> seenOnThePool(Runnable submitted, AtomicReference<Optional<String>> seen) throws Exception {
        pool.submit(submitted).get(5, TimeUnit.SECONDS);
        return seen.get();
    }

    @Test
    @DisplayName("a task a context-propagating executor runs sees the submitter's tenant; the thread keeps none")
    void tenantContextTravelsToContextPropagatingExecutors() throws Exception {
        new TenantAdmissionConfig();
        ContextPropagatingTaskDecorator decorator = new ContextPropagatingTaskDecorator();
        AtomicReference<Optional<String>> seen = new AtomicReference<>();

        try (TenantContext.Scope alpha = TenantContext.open("alpha")) {
            assertThat(seenOnThePool(decorator.decorate(() -> seen.set(TenantContext.current())), seen)).contains("alpha");
        }

        assertThat(seenOnThePool(() -> seen.set(TenantContext.current()), seen)).isEmpty();
    }
}
