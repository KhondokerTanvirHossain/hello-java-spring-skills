package com.elioo.appointment.core.cache;

import java.time.Instant;

/**
 * A cached value and when it was written (GUIDE §9, accepted: P45). Younger than
 * {@code expire-after-write} it is fresh; younger than that plus {@code serve-stale-for} it may still
 * answer a transient failure of the remote.
 */
public record CacheEntry<V>(V value, Instant writtenAt) {
}
