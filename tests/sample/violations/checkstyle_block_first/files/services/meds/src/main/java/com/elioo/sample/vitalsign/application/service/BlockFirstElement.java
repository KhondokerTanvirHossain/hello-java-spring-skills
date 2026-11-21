package com.elioo.sample.vitalsign.application.service;

import reactor.core.publisher.Flux;

/** Violation: blocks for the first element. */
public final class BlockFirstElement {

    private BlockFirstElement() {
    }

    public static String first(Flux<String> values) {
        return values.blockFirst();
    }
}
