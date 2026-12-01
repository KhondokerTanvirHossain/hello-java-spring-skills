package com.elioo.sample.vitalsign.application.service;

import java.time.Duration;
import java.time.Instant;

/** Violation: reads the wall clock instead of the injected Clock. */
public final class ClockFreeDeadline {

    private ClockFreeDeadline() {
    }

    public static Instant inOneHour() {
        return Instant.now().plus(Duration.ofHours(1));
    }
}
