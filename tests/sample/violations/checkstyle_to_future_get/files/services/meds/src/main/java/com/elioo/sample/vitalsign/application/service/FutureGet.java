package com.elioo.sample.vitalsign.application.service;

import java.util.concurrent.ExecutionException;

import reactor.core.publisher.Mono;

/** Violation: blocks through a future. */
public final class FutureGet {

    private FutureGet() {
    }

    public static String get(Mono<String> value) throws InterruptedException, ExecutionException {
        return value.toFuture().get();
    }
}
