package {{root}}.{{feature}}.application.port.in.dto.request;

import java.util.UUID;

/**
 * One change of a {{Source}} to apply to this service's copy (GUIDE §16, accepted: P50), read from
 * its event by the listener. A record (decided: D5).
 *
 * @param id                 the {{Source}}'s id
 * @param version            its version after the change, from 1
 * @param deleted            whether the change is {@code DELETED}; the data fields are then null
 * @param {{ownerCamel}}Id   the {{owner}} it belongs to
 * @param type               FILL: one component per field the copy keeps
 */
public record Apply{{Source}}ChangeRequestDto(
        UUID id,
        long version,
        boolean deleted,
        UUID {{ownerCamel}}Id,
        String type
) {
}
