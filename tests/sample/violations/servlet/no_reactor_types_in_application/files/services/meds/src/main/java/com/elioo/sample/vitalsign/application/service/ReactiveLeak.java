package com.elioo.sample.vitalsign.application.service;

import reactor.core.publisher.Mono;

/** Violation: a servlet application class that returns a Reactor type. */
public final class ReactiveLeak {

    private ReactiveLeak() {
    }

    public static Mono<String> status() {
        return Mono.just("ok");
    }
}
