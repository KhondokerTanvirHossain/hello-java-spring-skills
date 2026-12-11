package com.elioo.sample.vitalsign.adapter.in.schedule;

import reactor.core.publisher.Mono;

/** Violation: a schedule job waits with block(Duration) only; an unbounded block() is for a messaging listener (P52). */
public final class VitalSignRefreshJob {

    private VitalSignRefreshJob() {
    }

    public static Integer run() {
        return Mono.just(1).block();
    }
}
