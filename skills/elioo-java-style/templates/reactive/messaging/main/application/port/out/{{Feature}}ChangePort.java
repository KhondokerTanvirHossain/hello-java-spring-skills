package {{root}}.{{feature}}.application.port.out;

import {{root}}.core.messaging.ChangeType;
import {{root}}.{{feature}}.domain.{{Feature}};

import reactor.core.publisher.Mono;

/**
 * Publishes a {{Feature}}'s changes (GUIDE §16, accepted: P50). The use case calls it inside its
 * transaction, after the persistence write and before an Idempotency-Key's {@code complete}: the
 * change and its event commit together or not at all.
 */
public interface {{Feature}}ChangePort {

    /** The change {@code {{featureCamel}}} has just had, at its version after it. */
    Mono<Void> changed({{Feature}} {{featureCamel}}, ChangeType change);
}
