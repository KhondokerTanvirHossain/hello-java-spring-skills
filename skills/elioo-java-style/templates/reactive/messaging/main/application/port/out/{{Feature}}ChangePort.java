package {{root}}.{{feature}}.application.port.out;

import {{root}}.core.messaging.ChangeType;
import {{root}}.{{feature}}.domain.{{Feature}};

import reactor.core.publisher.Mono;

/**
 * Publishes a {{Feature}}'s changes (GUIDE §16, accepted: P50). The use case calls it inside its
 * transaction, after the persistence write and before an Idempotency-Key's {@code complete}: the
 * change and its event commit together or not at all. The slice's {@code Republisher} names
 * {@link #TOPIC} too.
 */
public interface {{Feature}}ChangePort {

    /**
     * The topic this service owns for {{Feature}} (spec §5.1): {@code <service>.<entity>.v<n>}. Here, on
     * the port, so the adapter writes to it and a republisher in the application layer names it
     * without depending on an adapter.
     */
    String TOPIC = "{{service}}.{{feature}}.v1";

    /** The change {@code {{featureCamel}}} has just had, at its version after it. */
    Mono<Void> changed({{Feature}} {{featureCamel}}, ChangeType change);
}
