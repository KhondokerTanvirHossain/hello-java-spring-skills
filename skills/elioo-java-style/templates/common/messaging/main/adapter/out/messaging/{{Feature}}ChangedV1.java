package {{root}}.{{feature}}.adapter.out.messaging;

import java.util.UUID;

import {{root}}.{{feature}}.domain.{{Feature}};

/**
 * A {{Feature}} as {@code {{service}}.{{feature}}.v1} publishes it (GUIDE §16, accepted: P50): the
 * event's {@code data}, the topic's public view, never the table's shape. Consumers copy this record
 * into their own code; {@code contracts/{{service}}.{{feature}}.v1.json} is its checked-in example.
 *
 * <p>Only what consumers need, and no personal data a consumer has no use for. Adding an optional
 * field is not a breaking change; any other change to this record is a new topic version
 * ({@code {{Feature}}ChangedV2} on {@code {{service}}.{{feature}}.v2}), published alongside this one.
 *
 * @param {{featureCamel}}Id the record's id, the event's key
 * @param {{ownerCamel}}Id   the {{owner}} it belongs to
 * @param type               the {@code {{Feature}}Type} name
 */
public record {{Feature}}ChangedV1(
        UUID {{featureCamel}}Id,
        UUID {{ownerCamel}}Id,
        String type
        // FILL: only what consumers need
) {

    public static {{Feature}}ChangedV1 of({{Feature}} {{featureCamel}}) {
        return new {{Feature}}ChangedV1({{featureCamel}}.getId(), {{featureCamel}}.get{{Owner}}Id(),
                {{featureCamel}}.getType().name());
    }
}
