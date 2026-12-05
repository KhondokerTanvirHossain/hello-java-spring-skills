package {{root}}.core.messaging;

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
     * @return emits how many entities were written
     */
    Mono<Long> republishAll();
}
