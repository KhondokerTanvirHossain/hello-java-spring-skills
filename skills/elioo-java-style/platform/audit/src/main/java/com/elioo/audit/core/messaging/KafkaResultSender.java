package com.elioo.audit.core.messaging;

import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * The service's one Kafka producer, in the kit's messaging package (the architecture rules keep the producers here): the
 * answers to the registry's tenant commands. Only with {@code elioo.audit.tenancy.enabled}; the audit trail itself is
 * consumed, never published. Strings, as Boot's {@code KafkaTemplate} sends them by default.
 */
@Component
@ConditionalOnProperty(name = "elioo.audit.tenancy.enabled", havingValue = "true")
public class KafkaResultSender implements ResultSender {

    private static final long SEND_TIMEOUT_SECONDS = 30;

    private final KafkaTemplate<String, String> kafka;

    public KafkaResultSender(KafkaTemplate<String, String> kafka) {
        this.kafka = Objects.requireNonNull(kafka, "kafka");
    }

    @Override
    public void send(String topic, String key, String value) {
        try {
            kafka.send(topic, key, value).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while writing to " + topic, e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("the message to " + topic + " was not written", e);
        }
    }
}
