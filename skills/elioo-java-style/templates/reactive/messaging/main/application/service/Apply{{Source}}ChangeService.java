package {{root}}.{{feature}}.application.service;

import java.util.UUID;

import org.springframework.stereotype.Service;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.{{feature}}.application.port.in.Apply{{Source}}ChangeUseCase;
import {{root}}.{{feature}}.application.port.in.dto.request.Apply{{Source}}ChangeRequestDto;
import {{root}}.{{feature}}.application.port.out.{{Source}}ViewPort;
import {{root}}.{{feature}}.domain.{{Source}}View;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Implements {@link Apply{{Source}}ChangeUseCase}: one version-conditional write per event (GUIDE
 * §16, accepted: P50). The rule is the domain's ({@link {{Source}}View#create}); an event the rule
 * refuses is {@code FIELD_INVALID}, which the listener's error handler dead-letters after its
 * attempts, and a database that is down is {@code DATABASE_ERROR}, which it retries in place.
 *
 * <p>Logs follow GUIDE §7: DEBUG entry, WARN where an event is refused, INFO when the copy changed,
 * DEBUG when an older or repeated event changed nothing, DEBUG pass-through with
 * {@code ErrorCodes.of(e)}. Ids and versions only (accepted: P32).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class Apply{{Source}}ChangeService implements Apply{{Source}}ChangeUseCase {

    private final {{Source}}ViewPort {{sourceCamel}}ViewPort;

    @Override
    public Mono<Void> apply(Apply{{Source}}ChangeRequestDto change) {
        log.debug("Applying {{sourceCamel}} change: id={}, version={}, deleted={}",
                change.id(), change.version(), change.deleted());
        return Mono.defer(() -> write(change))
                .doOnSuccess(changed -> {
                    if (Boolean.TRUE.equals(changed)) {
                        log.info("{{Source}} copy updated: id={}, version={}, deleted={}",
                                change.id(), change.version(), change.deleted());
                    } else {
                        log.debug("{{Source}} change older than the copy, ignored: id={}, version={}",
                                change.id(), change.version());
                    }
                })
                .doOnError(e -> log.debug("Applying {{sourceCamel}} change failed: id={}, error={}",
                        change.id(), ErrorCodes.of(e)))
                .then();
    }

    @Override
    public Mono<Void> removeTombstoned(UUID id) {
        log.debug("Removing deleted {{sourceCamel}} copy: id={}", id);
        return {{sourceCamel}}ViewPort.removeTombstoned(id)
                .doOnSuccess(removed -> log.info("{{Source}} tombstone applied: id={}, removed={}", id, removed))
                .doOnError(e -> log.debug("Removing deleted {{sourceCamel}} copy failed: id={}, error={}",
                        id, ErrorCodes.of(e)))
                .then();
    }

    /** The rule first, then one write; true when it changed the copy. */
    private Mono<Boolean> write(Apply{{Source}}ChangeRequestDto change) {
        {{Source}}View view = null;
        try {
            if (change.deleted()) {
                {{Source}}View.requireIdentity(change.id(), change.version());
            } else {
                view = {{Source}}View.create(change.id(), change.version(), change.{{ownerCamel}}Id(), change.type());
            }
        } catch (AppException e) {
            log.warn("{{Source}} change refused: id={}, version={}, code={}", change.id(), change.version(),
                    e.getErrorCode());
            return Mono.error(e);
        }
        return change.deleted()
                ? {{sourceCamel}}ViewPort.markDeleted(change.id(), change.version())
                : {{sourceCamel}}ViewPort.upsert(view);
    }
}
