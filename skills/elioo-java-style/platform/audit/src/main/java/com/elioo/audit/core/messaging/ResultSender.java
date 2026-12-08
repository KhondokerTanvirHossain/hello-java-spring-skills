package com.elioo.audit.core.messaging;

/** Writes one message to a topic, and returns once the broker has it: the one place the service publishes (T§5.7, R4). */
public interface ResultSender {

    /**
     * @throws IllegalStateException the broker did not acknowledge the message in time
     */
    void send(String topic, String key, String value);
}
