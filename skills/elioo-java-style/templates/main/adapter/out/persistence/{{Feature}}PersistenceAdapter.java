package {{root}}.{{feature}}.adapter.out.persistence;

import java.util.UUID;

import org.springframework.stereotype.Component;

import {{root}}.core.util.exception.AppException;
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
 * <p>Maps domain &lt;-&gt; entity by hand so the FK and audit columns are set explicitly.
 * Every database failure becomes {@code AppException(DATABASE_ERROR)} with the cause attached,
 * logged here, once, with the stack trace. Reads and writes log ids at DEBUG, never objects.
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
                .doOnError(e -> log.error("{{Feature}} insert failed: {{ownerCamel}}Id={}", {{featureCamel}}.get{{Owner}}Id(), e))
                .onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save {{featureCamel}}", e));
    }

    @Override
    public Flux<{{Feature}}> findLiveBy{{Owner}}IdAndType(UUID {{ownerCamel}}Id, {{Feature}}Type type) {
        return repository.findLiveBy{{Owner}}IdAndType({{ownerCamel}}Id.toString(), type.name())
                .map(mapper::toDomain)
                .doOnComplete(() -> log.debug("{{Feature}} read: {{ownerCamel}}Id={}, type={}", {{ownerCamel}}Id, type))
                .doOnError(e -> log.error("{{Feature}} read failed: {{ownerCamel}}Id={}, type={}", {{ownerCamel}}Id, type, e))
                .onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to list {{featureCamel}}", e));
    }

    @Override
    public Mono<{{Feature}}> findLiveByIdAnd{{Owner}}Id(UUID id, UUID {{ownerCamel}}Id) {
        return repository.findLiveByIdAnd{{Owner}}Id(id.toString(), {{ownerCamel}}Id.toString())
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("{{Feature}} read: id={}, found={}", id, found != null))
                .doOnError(e -> log.error("{{Feature}} read failed: id={}", id, e))
                .onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read {{featureCamel}}", e));
    }
}
