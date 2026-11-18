package {{root}}.{{feature}}.adapter.out.persistence;

import org.springframework.stereotype.Component;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;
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

    @Override
    public Mono<{{Feature}}> create({{Feature}} {{featureCamel}}) {
        return repository.save(toEntity({{featureCamel}}))
                .map(this::toDomain)
                .doOnSuccess(saved -> log.debug("{{Feature}} persisted: id={}", saved.getId()))
                .doOnError(e -> log.error("{{Feature}} insert failed: {{ownerCamel}}Id={}", {{featureCamel}}.get{{Owner}}Id(), e))
                .onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save {{featureCamel}}", e));
    }

    @Override
    public Flux<{{Feature}}> findLiveBy{{Owner}}IdAndType(String {{ownerCamel}}Id, {{Feature}}Type type) {
        return repository.findLiveBy{{Owner}}IdAndType({{ownerCamel}}Id, type.name())
                .map(this::toDomain)
                .doOnComplete(() -> log.debug("{{Feature}} read: {{ownerCamel}}Id={}, type={}", {{ownerCamel}}Id, type))
                .doOnError(e -> log.error("{{Feature}} read failed: {{ownerCamel}}Id={}, type={}", {{ownerCamel}}Id, type, e))
                .onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to list {{featureCamel}}", e));
    }

    private {{Feature}}Entity toEntity({{Feature}} {{featureCamel}}) {
        {{Feature}}Entity entity = new {{Feature}}Entity();
        entity.setId({{featureCamel}}.getId());
        entity.set{{Owner}}Id({{featureCamel}}.get{{Owner}}Id());
        entity.setType({{featureCamel}}.getType().name());
        entity.setValue({{featureCamel}}.getValue());              // one line per column
        entity.setCreatedBy({{featureCamel}}.getCreatedBy());
        entity.setCreatedAt({{featureCamel}}.getCreatedAt());
        entity.setUpdatedBy({{featureCamel}}.getUpdatedBy());
        entity.setUpdatedAt({{featureCamel}}.getUpdatedAt());
        entity.setDeletedAt({{featureCamel}}.getDeletedAt());
        return entity;
    }

    private {{Feature}} toDomain({{Feature}}Entity entity) {
        return {{Feature}}.builder()
                .id(entity.getId())
                .{{ownerCamel}}Id(entity.get{{Owner}}Id())
                .type({{Feature}}Type.valueOf(entity.getType()))
                .value(entity.getValue())                             // one line per column
                .createdBy(entity.getCreatedBy())
                .createdAt(entity.getCreatedAt())
                .updatedBy(entity.getUpdatedBy())
                .updatedAt(entity.getUpdatedAt())
                .deletedAt(entity.getDeletedAt())
                .build();
    }
}
