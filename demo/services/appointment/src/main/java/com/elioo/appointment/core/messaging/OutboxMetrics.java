package com.elioo.appointment.core.messaging;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;

/**
 * The relay's meters (spec §5.5):
 * <ul>
 *   <li>{@code elioo.outbox.backlog}: the unpublished rows, as the leader's last count found them
 *       (a leader round counts at most every 10 s, housekeeping every hour);</li>
 *   <li>{@code elioo.outbox.oldest.age}: how long the oldest of them has waited, in seconds, worked
 *       out from the clock each time the gauge is read, so it keeps growing between counts while
 *       nothing is sent;</li>
 *   <li>{@code elioo.outbox.send.failures}: the rounds a send failed in;</li>
 *   <li>{@code elioo.outbox.relay.leader}: 1 while this instance leads, else 0.</li>
 * </ul>
 * Only the leader reports the backlog: an instance that does not lead (a follower, one that lost
 * the lock, one stopping) reports no rows and no age, never a count it made earlier, whose age would
 * keep growing. So a dashboard takes the maximum across instances, and that is the leader's.
 *
 * <p>A service with several databases (P51) runs one relay per database, and each relay's meters carry the tag
 * {@code database=<alias>}; a service with one database tags nothing, as before.
 */
public final class OutboxMetrics {

    private final Clock clock;
    private final AtomicReference<Waiting> waiting = new AtomicReference<>(Waiting.NONE);
    private final AtomicInteger leader = new AtomicInteger();
    private final Counter sendFailures;

    /**
     * The meters of a service with one database: no tag.
     *
     * @param registry where the meters go
     * @param clock    the clock the backlog's age is counted on, the outbox store's
     */
    public OutboxMetrics(MeterRegistry registry, Clock clock) {
        this(registry, clock, null);
    }

    /**
     * @param registry where the meters go
     * @param clock    the clock the backlog's age is counted on, the outbox store's
     * @param database the alias of the database this relay works on, its meters' {@code database} tag; null for none
     */
    public OutboxMetrics(MeterRegistry registry, Clock clock, String database) {
        Objects.requireNonNull(registry, "registry");
        this.clock = Objects.requireNonNull(clock, "clock");
        Tags tags = database == null ? Tags.empty() : Tags.of("database", database);
        // The gauges read these fields, which live as long as this object.
        Gauge.builder("elioo.outbox.backlog", waiting, current -> current.get().rows())
                .description("Outbox rows waiting to be sent")
                .baseUnit("rows")
                .tags(tags)
                .register(registry);
        Gauge.builder("elioo.outbox.oldest.age", this, OutboxMetrics::oldestAgeSeconds)
                .description("How long the oldest waiting outbox row has waited")
                .baseUnit("seconds")
                .tags(tags)
                .register(registry);
        Gauge.builder("elioo.outbox.relay.leader", leader, AtomicInteger::get)
                .description("1 while this instance relays the outbox, else 0")
                .tags(tags)
                .register(registry);
        this.sendFailures = Counter.builder("elioo.outbox.send.failures")
                .description("Relay rounds ended by a failed send")
                .tags(tags)
                .register(registry);
    }

    /**
     * Whether this instance leads the relay, as the round's lock answered. Not leading clears the
     * backlog: only the leader reports it.
     */
    public void leader(boolean held) {
        leader.set(held ? 1 : 0);
        if (!held) {
            waiting.set(Waiting.NONE);
        }
    }

    /** One round ended by a failed send. */
    public void sendFailed() {
        sendFailures.increment();
    }

    /**
     * The backlog as just counted, on this object's clock: the oldest row's creation time is kept,
     * not its age, so the age is current whenever it is read.
     */
    public void backlog(Backlog current) {
        Objects.requireNonNull(current, "backlog");
        waiting.set(current.rows() == 0 ? Waiting.NONE
                : new Waiting(current.rows(), clock.instant().minus(current.oldestAge())));
    }

    private double oldestAgeSeconds() {
        Instant oldest = waiting.get().oldestCreatedAt();
        if (oldest == null) {
            return 0;
        }
        Duration age = Duration.between(oldest, clock.instant());
        return age.isNegative() ? 0 : age.toMillis() / 1000.0;
    }

    /** The rows waiting, and when the oldest was written; null when none waits. */
    private record Waiting(long rows, Instant oldestCreatedAt) {

        static final Waiting NONE = new Waiting(0, null);
    }
}
