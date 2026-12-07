package {{root}}.{{feature}}.adapter.out.messaging;

import java.util.UUID;

import org.springframework.stereotype.Component;

import {{root}}.core.audit.AuditAction;
import {{root}}.core.audit.AuditOutbox;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.application.port.out.{{Feature}}AuditPort;
import {{root}}.{{feature}}.application.port.out.dto.{{Feature}}AuditView;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Writes an audited record's audit events ({{Feature}}) to the outbox, in the caller's transaction (GUIDE §17, accepted:
 * P46); the kit's relay sends them to the service's audit topic later. The entity type is
 * {@code {{table-kebab}}}, the entity id the view's id.
 *
 * <p>A failed write is {@code AppException(DATABASE_ERROR)} with the cause attached, logged here, once,
 * by id and never with a value: the use case's transaction rolls back with it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}AuditAdapter implements {{Feature}}AuditPort {

    private static final String ENTITY_TYPE = "{{table-kebab}}";

    private final AuditOutbox auditOutbox;

    @Override
    public Mono<Void> changed({{Feature}}AuditView before, {{Feature}}AuditView after, AuditAction action) {
        UUID id = (after != null ? after : before).id();
        return auditOutbox.changed(ENTITY_TYPE, id, before, after, action)
                .doOnSuccess(written -> log.debug("{{Feature}} change audited: id={}, action={}", id, action.name()))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("{{Feature}} change not audited: id={}, action={}", id, action.name(), e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to write the {{featureCamel}} audit event", e));
    }

    @Override
    public Mono<Void> viewed({{Feature}}AuditView view, String purpose) {
        return auditOutbox.viewed(ENTITY_TYPE, view.id(), view, purpose)
                .doOnSuccess(written -> log.debug("{{Feature}} view audited: id={}, purpose={}", view.id(), purpose))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("{{Feature}} view not audited: id={}, purpose={}", view.id(), purpose, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to write the {{featureCamel}} audit event", e));
    }
}
