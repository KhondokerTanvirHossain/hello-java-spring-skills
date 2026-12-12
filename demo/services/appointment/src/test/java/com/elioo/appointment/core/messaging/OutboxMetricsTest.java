package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The relay's meters (spec §5.5): the backlog's age keeps growing between counts. */
@DisplayName("OutboxMetrics")
class OutboxMetricsTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    /** A clock the test moves on. */
    private static final class MovingClock extends Clock {

        private Instant now = NOW;

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MovingClock clock = new MovingClock();
    private final OutboxMetrics metrics = new OutboxMetrics(registry, clock);

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }

    @Test
    @DisplayName("the oldest row's age is read from the clock: it grows between counts while the rows wait")
    void oldestAgeGrowsBetweenRefreshes() {
        metrics.backlog(new Backlog(2, Duration.ofSeconds(90)));
        assertThat(gauge("elioo.outbox.backlog")).isEqualTo(2.0);
        assertThat(gauge("elioo.outbox.oldest.age")).isEqualTo(90.0);

        clock.advance(Duration.ofSeconds(30));

        assertThat(gauge("elioo.outbox.backlog")).isEqualTo(2.0);
        assertThat(gauge("elioo.outbox.oldest.age")).isEqualTo(120.0);
    }

    @Test
    @DisplayName("an empty backlog has no age, however long ago it was counted")
    void emptyBacklogHasNoAge() {
        assertThat(gauge("elioo.outbox.oldest.age")).isZero();
        metrics.backlog(new Backlog(3, Duration.ofSeconds(10)));
        metrics.backlog(new Backlog(0, Duration.ZERO));

        clock.advance(Duration.ofMinutes(5));

        assertThat(gauge("elioo.outbox.backlog")).isZero();
        assertThat(gauge("elioo.outbox.oldest.age")).isZero();
    }

    @Test
    @DisplayName("not leading clears the backlog: no rows and an age that does not grow, until a leader counts again")
    void notLeadingClearsTheBacklog() {
        metrics.leader(true);
        metrics.backlog(new Backlog(2, Duration.ofSeconds(90)));

        metrics.leader(false);
        clock.advance(Duration.ofHours(1));

        assertThat(gauge("elioo.outbox.backlog")).isZero();
        assertThat(gauge("elioo.outbox.oldest.age")).isZero();

        metrics.leader(true);
        metrics.backlog(new Backlog(1, Duration.ofSeconds(5)));
        assertThat(gauge("elioo.outbox.backlog")).isEqualTo(1.0);
        assertThat(gauge("elioo.outbox.oldest.age")).isEqualTo(5.0);
    }

    @Test
    @DisplayName("leader is 1 or 0 as the round's lock answered; each failed round counts once")
    void leaderAndFailures() {
        metrics.leader(true);
        assertThat(gauge("elioo.outbox.relay.leader")).isEqualTo(1.0);
        metrics.leader(false);
        assertThat(gauge("elioo.outbox.relay.leader")).isZero();

        metrics.sendFailed();
        metrics.sendFailed();

        assertThat(registry.get("elioo.outbox.send.failures").counter().count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("a relay of one database among several (P51) tags its meters database=<alias>, so the relays' meters stay apart")
    void eachDatabasesRelayTagsItsMeters() {
        SimpleMeterRegistry shared = new SimpleMeterRegistry();
        OutboxMetrics first = new OutboxMetrics(shared, clock, "shared-1");
        OutboxMetrics second = new OutboxMetrics(shared, clock, "own-1");

        first.backlog(new Backlog(2, Duration.ofSeconds(30)));
        second.backlog(new Backlog(5, Duration.ofSeconds(60)));
        second.sendFailed();

        assertThat(shared.get("elioo.outbox.backlog").tag("database", "shared-1").gauge().value()).isEqualTo(2.0);
        assertThat(shared.get("elioo.outbox.backlog").tag("database", "own-1").gauge().value()).isEqualTo(5.0);
        assertThat(shared.get("elioo.outbox.send.failures").tag("database", "own-1").counter().count()).isEqualTo(1.0);
        assertThat(shared.get("elioo.outbox.send.failures").tag("database", "shared-1").counter().count()).isZero();
        assertThat(registry.get("elioo.outbox.backlog").gauge().getId().getTag("database"))
                .as("one database: no tag, as before").isNull();
    }
}
