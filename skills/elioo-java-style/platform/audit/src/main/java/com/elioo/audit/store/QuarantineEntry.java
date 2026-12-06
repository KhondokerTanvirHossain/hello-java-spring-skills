package com.elioo.audit.store;

import java.time.Instant;

/**
 * Where a quarantined record came from and why it was put aside: never its key, value or headers (GUIDE §17).
 *
 * @param errorClass the failure's class name, never its message
 */
public record QuarantineEntry(String topic, int partition, long offset, String errorClass, Instant quarantinedAt) {
}
