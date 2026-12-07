package {{root}}.{{feature}}.application.port.in;

import java.util.UUID;

import {{root}}.{{feature}}.application.port.in.dto.request.Apply{{Source}}ChangeRequestDto;

/**
 * Keeps this service's copy of the {{Source}}s it reads (GUIDE §16, accepted: P50). Called by the
 * listener, one event at a time; an event at the copy's version or older changes nothing, so a
 * duplicate, a late older event or a replay is harmless.
 */
public interface Apply{{Source}}ChangeUseCase {

    /** {@code DELETED} marks the copy deleted and clears its data; any other change upserts it. */
    void apply(Apply{{Source}}ChangeRequestDto change);

    /** The tombstone: removes the copy once it is marked deleted; a live copy stays. */
    void removeTombstoned(UUID id);
}
