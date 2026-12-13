package com.elioo.appointment.core.flags;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The refresher's meters (P41, F96), so a service running on old flags shows on a dashboard and not
 * only in one WARN line:
 * <ul>
 *   <li>{@code elioo.flags.refresh.failures}: the refreshes that failed, whole or in part, tagged
 *       {@code error} with the code the WARN shows ({@code HTTP_503}, {@code TIMEOUT},
 *       {@code BODY_TOO_LARGE}, else the failure's class): a few values, never a URL or a message;</li>
 *   <li>{@code elioo.flags.refresh.age}: the seconds since the last refresh that fetched all of the
 *       service's flags, worked out from the clock each time the gauge is read, so it keeps growing
 *       while refreshes fail. It counts from this object's creation, so a service that has never
 *       loaded its flags shows its uptime, not 0.</li>
 * </ul>
 * A refresh that applied the group but not the properties (they failed) counts as a failure and
 * does not reset the age: the service runs on old switches and old tenant overrides.
 */
public final class FlagRefreshMetrics {

    static final String FAILURES = "elioo.flags.refresh.failures";
    static final String AGE = "elioo.flags.refresh.age";

    private final MeterRegistry registry;
    private final Clock clock;
    private final AtomicReference<Instant> lastSuccess;

    /**
     * @param registry where the meters go
     * @param clock    the clock the age is counted on
     */
    public FlagRefreshMetrics(MeterRegistry registry, Clock clock) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.lastSuccess = new AtomicReference<>(clock.instant());
        // The gauge reads this object, which lives as long as the updater that holds it.
        Gauge.builder(AGE, this, FlagRefreshMetrics::ageSeconds)
                .description("Time since the service last fetched all of its flags")
                .baseUnit("seconds")
                .register(registry);
    }

    /** A refresh fetched all of the service's flags: the age starts again from 0. */
    public void succeeded() {
        lastSuccess.set(clock.instant());
    }

    /** A refresh failed, whole or in part, with this error code; the age keeps growing. */
    public void failed(String code) {
        Counter.builder(FAILURES)
                .description("Flag refreshes that failed, whole or in part")
                .tag("error", code)
                .register(registry)
                .increment();
    }

    private double ageSeconds() {
        Duration age = Duration.between(lastSuccess.get(), clock.instant());
        return age.isNegative() ? 0 : age.toMillis() / 1000.0;
    }
}
