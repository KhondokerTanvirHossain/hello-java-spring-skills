package {{root}}.{{feature}}.adapter.out.persistence;

import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.out.persistence.mapper.{{Feature}}EntityMapper;
import {{root}}.{{feature}}.adapter.out.persistence.repository.{{Feature}}R2dbcRepository;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * R2DBC persistence adapter for {{Feature}}.
 *
 * <p>Maps through {{Feature}}EntityMapper (MapStruct, D9); audit columns come from Spring Data auditing (D11).
 * A constraint violation becomes {@code AppException(CONFLICT)}, logged by constraint name without
 * the driver's exception (P17); every other database failure becomes
 * {@code AppException(DATABASE_ERROR)} with the cause attached, logged here, once, with the stack
 * trace. An {@code AppException} passes through as it is, on reads as on the write: the base
 * layer's own refusal (a criteria or sort key the entity does not map: {@code FIELD_INVALID}) is the
 * caller's error. Reads and writes log ids at DEBUG, never objects.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}PersistenceAdapter implements {{Feature}}PersistencePort {

    private final {{Feature}}R2dbcRepository repository;
    private final {{Feature}}EntityMapper mapper;

    @Override
    public Mono<{{Feature}}> create({{Feature}} {{featureCamel}}) {
        return repository.save(mapper.toEntity({{featureCamel}}))
                .map(mapper::toDomain)
                .doOnSuccess(saved -> log.debug("{{Feature}} persisted: id={}", saved.getId()))
                .onErrorMap(DataIntegrityViolationException.class, e -> refused({{featureCamel}}, e))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("{{Feature}} insert failed: id={}, {{ownerCamel}}Id={}", {{featureCamel}}.getId(), {{featureCamel}}.get{{Owner}}Id(), e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save {{featureCamel}}", e));
    }

    @Override
    public Flux<{{Feature}}> findLiveBy{{Owner}}IdAndType(UUID {{ownerCamel}}Id, {{Feature}}Type type) {
        return repository.findLiveBy{{Owner}}IdAndType({{ownerCamel}}Id, type.name())
                .map(mapper::toDomain)
                .doOnComplete(() -> log.debug("{{Feature}} read: {{ownerCamel}}Id={}", {{ownerCamel}}Id))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("{{Feature}} read failed: {{ownerCamel}}Id={}", {{ownerCamel}}Id, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to list {{featureCamel}}", e));
    }

    @Override
    public Mono<{{Feature}}> findLiveByIdAnd{{Owner}}Id(UUID id, UUID {{ownerCamel}}Id) {
        return repository.findLiveByIdAndOwner(id, {{ownerCamel}}Id)
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("{{Feature}} read: id={}, found={}", id, found != null))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("{{Feature}} read failed: id={}", id, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read {{featureCamel}}", e));
    }

    /**
     * A write the database refused by a constraint (accepted: P17): logged by the constraint's
     * name and ids only. The driver's exception is dropped, not wrapped: its message carries the
     * row's values ({@code Key (column)=(value)}).
     */
    private AppException refused({{Feature}} {{featureCamel}}, DataIntegrityViolationException e) {
        log.warn("{{Feature}} insert refused: constraint={}, id={}, {{ownerCamel}}Id={}",
                ErrorCodes.constraintName(e), {{featureCamel}}.getId(), {{featureCamel}}.get{{Owner}}Id());
        return new AppException(ErrorCode.CONFLICT);
    }
}
