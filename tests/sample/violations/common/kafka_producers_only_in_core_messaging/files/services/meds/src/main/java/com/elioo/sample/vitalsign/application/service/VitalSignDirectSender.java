package com.elioo.sample.vitalsign.application.service;

import org.springframework.kafka.core.KafkaTemplate;

/**
 * Violation: a service sends to Kafka itself. A data change reaches Kafka only through the
 * outbox, in the write's transaction (P50).
 */
public class VitalSignDirectSender {

    private final KafkaTemplate<String, String> kafka;

    public VitalSignDirectSender(KafkaTemplate<String, String> kafka) {
        this.kafka = kafka;
    }

    public void send(String key, String value) {
        kafka.send("meds.vitalsign.v1", key, value);
    }
}
