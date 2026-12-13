package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The refresher's meters (F96): the age grows while refreshes fail; every failure counts under its code. */
@DisplayName("FlagRefreshMetrics")
class FlagRefreshMetricsTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");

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
    private final FlagRefreshMetrics metrics = new FlagRefreshMetrics(registry, clock);

    private double age() {
        return registry.get(FlagRefreshMetrics.AGE).gauge().value();
    }

    private double failures(String code) {
        return registry.get(FlagRefreshMetrics.FAILURES).tag("error", code).counter().count();
    }

    @Test
    @DisplayName("before any refresh the age counts from startup: a service that never loads its flags shows it")
    void ageCountsFromStartup() {
        assertThat(age()).isZero();

        clock.advance(Duration.ofMinutes(3));

        assertThat(age()).isEqualTo(180.0);
    }

    @Test
    @DisplayName("a success starts the age again; failures leave it growing and count under their code")
    void failuresKeepTheAgeGrowing() {
        clock.advance(Duration.ofSeconds(40));
        metrics.succeeded();
        assertThat(age()).isZero();

        clock.advance(Duration.ofSeconds(30));
        metrics.failed("HTTP_503");
        clock.advance(Duration.ofSeconds(30));
        metrics.failed("HTTP_503");
        metrics.failed(FlagSnapshotUpdater.FetchFailure.BODY_TOO_LARGE);

        assertThat(age()).isEqualTo(60.0);
        assertThat(failures("HTTP_503")).isEqualTo(2.0);
        assertThat(failures(FlagSnapshotUpdater.FetchFailure.BODY_TOO_LARGE)).isEqualTo(1.0);

        metrics.succeeded();
        assertThat(age()).isZero();
        assertThat(failures("HTTP_503")).as("a counter never goes back").isEqualTo(2.0);
    }
}
