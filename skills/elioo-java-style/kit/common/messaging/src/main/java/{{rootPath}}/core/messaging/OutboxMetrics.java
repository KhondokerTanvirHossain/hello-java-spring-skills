package {{root}}.core.messaging;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The relay's meters (spec §5.5):
 * <ul>
 *   <li>{@code elioo.outbox.backlog}: the unpublished rows, as housekeeping last counted them;</li>
 *   <li>{@code elioo.outbox.oldest.age}: how long the oldest of them has waited, in seconds;</li>
 *   <li>{@code elioo.outbox.send.failures}: the rounds a send failed in;</li>
 *   <li>{@code elioo.outbox.relay.leader}: 1 while this instance leads, else 0.</li>
 * </ul>
 * Every instance reports the backlog of the one shared table: a dashboard takes the maximum, not
 * the sum.
 */
public final class OutboxMetrics {

    private final AtomicReference<Backlog> backlog = new AtomicReference<>(new Backlog(0, Duration.ZERO));
    private final AtomicInteger leader = new AtomicInteger();
    private final Counter sendFailures;

    public OutboxMetrics(MeterRegistry registry) {
        Objects.requireNonNull(registry, "registry");
        // The gauges read these fields, which live as long as this object.
        Gauge.builder("elioo.outbox.backlog", backlog, current -> current.get().rows())
                .description("Outbox rows waiting to be sent")
                .baseUnit("rows")
                .register(registry);
        Gauge.builder("elioo.outbox.oldest.age", backlog, current -> current.get().oldestAge().toMillis() / 1000.0)
                .description("How long the oldest waiting outbox row has waited")
                .baseUnit("seconds")
                .register(registry);
        Gauge.builder("elioo.outbox.relay.leader", leader, AtomicInteger::get)
                .description("1 while this instance relays the outbox, else 0")
                .register(registry);
        this.sendFailures = Counter.builder("elioo.outbox.send.failures")
                .description("Relay rounds ended by a failed send")
                .register(registry);
    }

    /** Whether this instance leads the relay, as the round's lock answered. */
    public void leader(boolean held) {
        leader.set(held ? 1 : 0);
    }

    /** One round ended by a failed send. */
    public void sendFailed() {
        sendFailures.increment();
    }

    /** The backlog as housekeeping counted it. */
    public void backlog(Backlog current) {
        backlog.set(Objects.requireNonNull(current, "backlog"));
    }
}
