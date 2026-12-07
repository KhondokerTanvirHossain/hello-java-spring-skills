package {{root}}.{{feature}}.application.port.out;

import java.util.Optional;
import java.util.UUID;

import {{root}}.{{feature}}.domain.{{Source}}View;

/**
 * Storage for the {{Source}} copy (GUIDE §9, §16). Every write is conditional on the version: the
 * answer is false when the event was older than the row, or repeated, and nothing changed.
 */
public interface {{Source}}ViewPort {

    /** Inserts the copy, or updates it when {@code view}'s version is newer; false: ignored. */
    boolean upsert({{Source}}View view);

    /** Marks the copy deleted at {@code version} and clears its data, or leaves a deleted marker for an id never seen. */
    boolean markDeleted(UUID id, long version);

    /** Removes the copy only when it is marked deleted. */
    boolean removeTombstoned(UUID id);

    /** The live copy; empty when the id is unknown or deleted. */
    Optional<{{Source}}View> findLiveById(UUID id);
}
