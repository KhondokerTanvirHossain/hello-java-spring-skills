package com.elioo.appointment.core.tenancy;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import com.elioo.appointment.core.messaging.RepublishTenants;

/**
 * The tenants a republish runs for, from the {@link TenantDirectory} (P51): every tenant not {@code removed} and, when
 * tenants are placed in schemas ({@code isolation=schema}), placed in this service's context; with
 * {@code isolation=rls} every tenant not removed (R20). In slug order. A republish run starts the directory's source
 * with the context, so it waits for the directory to have been read to the end once, at most {@code timeout}.
 */
final class DirectoryRepublishTenants implements RepublishTenants {

    private static final long POLL_MILLIS = 100;

    private final TenantDirectory directory;
    private final TenancyProperties properties;
    private final Supplier<Duration> timeout;

    /** @param timeout {@code elioo.migrate.directory-timeout}, read when a republish asks for the tenants */
    DirectoryRepublishTenants(TenantDirectory directory, TenancyProperties properties, Supplier<Duration> timeout) {
        this.directory = Objects.requireNonNull(directory, "directory");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
    }

    /**
     * @throws IllegalStateException the directory was not read to the end within the timeout, or the wait was
     *                               interrupted
     */
    @Override
    public List<String> tenants() {
        awaitDirectory();
        return directory.all().stream()
                .filter(tenant -> tenant.status() != TenantStatus.REMOVED)
                .filter(tenant -> !properties.placesTenants() || tenant.placementFor(properties.context()).isPresent())
                .map(TenantRecord::id)
                .sorted(Comparator.naturalOrder())
                .toList();
    }

    private void awaitDirectory() {
        Duration wait = timeout.get();
        long deadline = System.nanoTime() + wait.toNanos();
        while (!directory.caughtUp()) {
            if (System.nanoTime() - deadline >= 0) {
                throw new IllegalStateException("The tenant directory was not read within " + wait);
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for the tenant directory", e);
            }
        }
    }
}
