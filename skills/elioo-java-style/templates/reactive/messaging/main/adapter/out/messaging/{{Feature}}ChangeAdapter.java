package {{root}}.{{feature}}.adapter.out.messaging;

import org.springframework.stereotype.Component;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.OutboxWriter;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.application.port.out.{{Feature}}ChangePort;
import {{root}}.{{feature}}.domain.{{Feature}};

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Writes a {{Feature}}'s change to the outbox, in the caller's transaction (GUIDE §16, accepted:
 * P50); the kit's relay sends it to {@value #TOPIC} later. The key is the id, the version the
 * record's version after the change, and the data its public view, {@link {{Feature}}ChangedV1}
 * ({@code null} on {@code DELETED}, which a tombstone follows).
 *
 * <p>A failed write is {@code AppException(DATABASE_ERROR)} with the cause attached, logged here,
 * once, by id: the use case's transaction rolls back with it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}ChangeAdapter implements {{Feature}}ChangePort {

    /** The topic this service owns for {{Feature}} (spec §5.1): {@code <service>.<entity>.v<n>}. */
    public static final String TOPIC = "{{service}}.{{feature}}.v1";

    private final OutboxWriter outboxWriter;

    @Override
    public Mono<Void> changed({{Feature}} {{featureCamel}}, ChangeType change) {
        return outboxWriter.write(TOPIC, {{featureCamel}}.getId(), change, {{featureCamel}}.getVersion(),
                        change.isDeleted() ? null : {{Feature}}ChangedV1.of({{featureCamel}}))
                .doOnSuccess(written -> log.debug("{{Feature}} change written to the outbox: id={}, version={}, change={}",
                        {{featureCamel}}.getId(), {{featureCamel}}.getVersion(), change))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("{{Feature}} change not written to the outbox: id={}, change={}",
                                {{featureCamel}}.getId(), change, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to write the {{featureCamel}} change", e));
    }
}
