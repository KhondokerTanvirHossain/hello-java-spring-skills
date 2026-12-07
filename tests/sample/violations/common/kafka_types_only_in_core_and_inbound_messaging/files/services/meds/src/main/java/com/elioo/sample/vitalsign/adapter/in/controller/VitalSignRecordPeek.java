package com.elioo.sample.vitalsign.adapter.in.controller;

import org.apache.kafka.clients.consumer.ConsumerRecord;

/**
 * Violation: a controller reads a Kafka record. Kafka types stay in core/messaging and the
 * inbound messaging adapters (P50).
 */
public final class VitalSignRecordPeek {

    private VitalSignRecordPeek() {
    }

    public static String keyOf(ConsumerRecord<String, String> consumed) {
        return consumed.key();
    }
}
