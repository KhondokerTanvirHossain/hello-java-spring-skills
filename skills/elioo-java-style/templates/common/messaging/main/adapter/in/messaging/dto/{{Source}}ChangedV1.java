package {{root}}.{{feature}}.adapter.in.messaging.dto;

import java.util.UUID;

/**
 * This service's copy of {@code {{sourceTopic}}}'s public view (GUIDE §16, accepted: P50): the
 * owner's {@code {{Source}}ChangedV1}, with only the fields this service reads. A field the owner
 * adds later is ignored when the event is read; a field the owner removes is a new topic version.
 *
 * @param {{sourceCamel}}Id the {{Source}}'s id, the event's key
 * @param {{ownerCamel}}Id  the {{owner}} it belongs to
 * @param type              FILL: what this service reads it for
 */
public record {{Source}}ChangedV1(
        UUID {{sourceCamel}}Id,
        UUID {{ownerCamel}}Id,
        String type
) {
}
