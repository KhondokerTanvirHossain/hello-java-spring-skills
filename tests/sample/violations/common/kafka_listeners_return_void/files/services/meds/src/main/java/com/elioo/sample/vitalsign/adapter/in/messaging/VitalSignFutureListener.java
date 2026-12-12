package com.elioo.sample.vitalsign.adapter.in.messaging;

import java.util.concurrent.CompletableFuture;

import org.springframework.kafka.annotation.KafkaListener;

/**
 * Violation: a listener returns a future. The container then acknowledges and moves on before the
 * write commits, and a partition's records run concurrently; a listener returns void (P50). A JDK
 * type, not a Mono, so the fixture breaks this rule alone on both stacks.
 */
public class VitalSignFutureListener {

    @KafkaListener(topics = "patient.patient.v1")
    public CompletableFuture<Void> on(String value) {
        return CompletableFuture.completedFuture(null);
    }
}
