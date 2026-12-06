package com.elioo.audit.store;

import java.util.List;

/**
 * A record as the broker held it, to be put aside in {@code audit_quarantine}: where it came from and
 * its raw bytes, never decoded or re-encoded. Kafka's own types stay in the inbound messaging adapter.
 *
 * @param topic     the source topic
 * @param partition the source partition
 * @param offset    the record's offset in that partition
 * @param key       the raw key; null when the record had none
 * @param value     the raw value; null for a tombstone
 * @param headers   the headers in the record's order
 */
public record QuarantinedRecord(String topic, int partition, long offset, byte[] key, byte[] value,
        List<Header> headers) {

    /**
     * One header.
     *
     * @param name  the header's name
     * @param value its raw value; null when it has none
     */
    public record Header(String name, byte[] value) {
    }
}
