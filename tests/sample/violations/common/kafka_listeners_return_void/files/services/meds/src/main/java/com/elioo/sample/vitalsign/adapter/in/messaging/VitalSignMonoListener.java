package com.elioo.sample.vitalsign.adapter.in.messaging;

import org.springframework.kafka.annotation.KafkaListener;

import reactor.core.publisher.Mono;

/**
 * Violation: a listener returns a Mono. The container then acknowledges and moves on before the
 * write commits, and a partition's records run concurrently; a listener returns void (P50).
 */
public class VitalSignMonoListener {

    @KafkaListener(topics = "patient.patient.v1")
    public Mono<Void> on(String value) {
        return Mono.empty();
    }
}
