package com.elioo.audit.core.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;

/**
 * Where a record that cannot be read or stored goes (GUIDE §17): nothing audit is dead-lettered, the
 * audit database keeps the raw record as long as the audit trail itself.
 */
@FunctionalInterface
public interface Quarantine {

    /**
     * Stores the raw record: key, value, headers, topic, partition, offset, the failure's class and
     * the time. Never the failure's message, which can quote the data.
     *
     * @return true when the record is stored; false when it is refused on purpose and dropped (a record of a
     *         tenant removed whole), which the quarantine itself counts and logs
     * @throws RuntimeException the record is not stored; the listener tries it again
     */
    boolean store(ConsumerRecord<?, ?> record, Exception failure);
}
