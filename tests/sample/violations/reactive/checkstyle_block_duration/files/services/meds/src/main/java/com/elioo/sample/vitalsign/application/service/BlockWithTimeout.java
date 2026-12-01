package com.elioo.sample.vitalsign.application.service;

import java.time.Duration;

import reactor.core.publisher.Mono;

/** Violation: blocks with a timeout. */
public final class BlockWithTimeout {

    private BlockWithTimeout() {
    }

    public static String get(Mono<String> value) {
        return value.block(Duration.ofSeconds(1));
    }
}
