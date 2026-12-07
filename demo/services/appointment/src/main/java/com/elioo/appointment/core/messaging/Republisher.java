package com.elioo.appointment.core.messaging;

import reactor.core.publisher.Mono;

/**
 * Republishes one topic (P50, spec §5.3): a slice that publishes an entity declares one bean of
 * this per topic it owns, and a run started with {@code --elioo.messaging.republish=<topic>} calls
 * it ({@link RepublishRunner}). A consumer that lost its copy, or a new one, rebuilds from what it
 * then reads.
 */
public interface Republisher {

    /** The topic this republishes, {@code <service>.<entity>.v<n>}. */
    String topic();

    /**
     * Writes every live entity of {@link #topic()} to the outbox as {@code UPDATED} at its current
     * version, page by page, each page in its own transaction. A soft-deleted entity is not written.
     *
     * <p>The page is read {@code FOR SHARE} (for example {@code SELECT … WHERE deleted_at IS NULL
     * AND id > :after ORDER BY id LIMIT :size FOR SHARE}), and its events are written in the same
     * transaction. Without the lock, a row whose update is written but not yet committed is read at
     * its old version, while the update's event already holds a lower {@code seq}: the topic would
     * get the newer version, then the older one, and compaction would keep the older. With it, the
     * read waits for that update to commit and reads its new version, and an update that comes
     * later waits for the page to commit; either way the key's last event is its newest version.
     *
     * <p>The page is read to its end ({@code collectList()}) before its first event is written. The
     * read and the writes run on the transaction's one connection, which takes a statement only once
     * the last one's rows are all read: an event written while the read still streams waits on that
     * read, and once a page holds more rows than the driver reads ahead (256), neither ends.
     *
     * @return emits how many entities were written
     */
    Mono<Long> republishAll();
}
