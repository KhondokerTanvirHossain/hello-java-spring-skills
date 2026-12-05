package {{root}}.{{feature}}.application.port.out;

import java.util.UUID;

import {{root}}.{{feature}}.domain.{{Source}}View;

import reactor.core.publisher.Mono;

/**
 * Storage for the {{Source}} copy (GUIDE §9, §16). Every write is conditional on the version: the
 * answer is false when the event was older than the row, or repeated, and nothing changed.
 */
public interface {{Source}}ViewPort {

    /** Inserts the copy, or updates it when {@code view}'s version is newer; false: ignored. */
    Mono<Boolean> upsert({{Source}}View view);

    /** Marks the copy deleted at {@code version} and clears its data, or leaves a deleted marker for an id never seen. */
    Mono<Boolean> markDeleted(UUID id, long version);

    /** Removes the copy only when it is marked deleted. */
    Mono<Boolean> removeTombstoned(UUID id);

    /** The live copy; empty when the id is unknown or deleted. */
    Mono<{{Source}}View> findLiveById(UUID id);
}
