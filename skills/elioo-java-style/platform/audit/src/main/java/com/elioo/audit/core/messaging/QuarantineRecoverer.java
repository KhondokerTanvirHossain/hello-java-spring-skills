package com.elioo.audit.core.messaging;

import java.util.Objects;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * The listeners' recoverer (GUIDE §17): runs when a poison record has used its attempts and hands it
 * to the {@link Quarantine}. It refuses a transient failure, as the messaging kit's recoverer does: a
 * record that failed on an unavailable dependency is retried in place, never put aside. A quarantine
 * that cannot store the record throws, and the error handler tries the record again; nothing is
 * dropped. Counts {@code elioo.audit.quarantined} by source topic; the log line names topic,
 * partition, offset, key and event id, never the value. A record the quarantine refused on purpose (its
 * tenant was removed whole) is neither logged as quarantined nor counted: the quarantine reports it.
 */
@Slf4j
final class QuarantineRecoverer implements ConsumerRecordRecoverer {

    static final String QUARANTINED = "elioo.audit.quarantined";

    private final Quarantine quarantine;
    private final MeterRegistry registry;

    QuarantineRecoverer(Quarantine quarantine, MeterRegistry registry) {
        this.quarantine = Objects.requireNonNull(quarantine, "quarantine");
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    @Override
    public void accept(ConsumerRecord<?, ?> record, Exception exception) {
        Exception failure = ListenerErrors.failureOf(exception);
        if (TransientFailures.isTransient(failure)) {
            throw new IllegalStateException("A dependency was unavailable at the record's last attempt: it is"
                    + " retried in place, not quarantined", failure);
        }
        if (!quarantine.store(record, failure)) {
            return;
        }
        log.error("Record quarantined: topic={} partition={} offset={} key={} eventId={} error={}",
                record.topic(), record.partition(), record.offset(), ListenerErrors.keyOf(record),
                ListenerErrors.eventIdOf(record), ListenerErrors.errorOf(failure),
                ListenerErrors.stackTraceOf(failure));
        Counter.builder(QUARANTINED).tag("topic", record.topic())
                .description("Records put in audit_quarantine, by source topic")
                .register(registry)
                .increment();
    }
}
