package com.elioo.sample.vitalsign.adapter.in.messaging;

import reactor.core.publisher.Mono;

/** Violation: block() is allowed only in a *Listener class of adapter/in/messaging (P50). */
public final class VitalSignEventMapper {

    private VitalSignEventMapper() {
    }

    public static Integer map() {
        return Mono.just(1).block();
    }
}
