package com.elioo.sample.vitalsign.application.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** Violation: builds its own system clock instead of using the injected Clock (accepted: P29). */
public final class SystemClockDeadline {

    private SystemClockDeadline() {
    }

    public static Instant inOneHour() {
        return Clock.systemUTC().instant().plus(Duration.ofHours(1));
    }
}
