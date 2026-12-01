package {{root}}.{{feature}}.adapter.out.persistence;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.stereotype.Component;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.out.persistence.mapper.{{Feature}}EntityMapper;
import {{root}}.{{feature}}.adapter.out.persistence.repository.{{Feature}}JdbcRepository;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Spring Data JDBC persistence adapter for {{Feature}}.
 *
 * <p>Maps through {{Feature}}EntityMapper (MapStruct, D9); audit columns come from Spring Data auditing (D11).
 * A constraint violation becomes {@code AppException(CONFLICT)}, logged by constraint name without
 * the driver's exception (P17). Every other failure (a {@code DataAccessException}, a pool with no
 * free connection included, or a row the mapper cannot read back) becomes
 * {@code AppException(DATABASE_ERROR)} with the cause attached, logged here, once, with the stack
 * trace, as on the reactive stack. An {@code AppException} passes through as it is: the base
 * layer's own refusal (a sort property the entity does not map: {@code FIELD_INVALID}) is the
 * caller's error. Reads and writes log ids at DEBUG, never objects.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}PersistenceAdapter implements {{Feature}}PersistencePort {

    private final {{Feature}}JdbcRepository repository;
    private final {{Feature}}EntityMapper mapper;

    @Override
    public {{Feature}} create({{Feature}} {{featureCamel}}) {
        try {
            {{Feature}} saved = mapper.toDomain(repository.save(mapper.toEntity({{featureCamel}})));
            log.debug("{{Feature}} persisted: id={}", saved.getId());
            return saved;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            // Spring Data JDBC wraps a failed statement in DbActionExecutionException: the
            // constraint violation is its cause.
            if (e instanceof DataAccessException dataAccess && dataAccess.contains(DataIntegrityViolationException.class)) {
                throw refused({{featureCamel}}, dataAccess);
            }
            log.error("{{Feature}} insert failed: id={}, {{ownerCamel}}Id={}", {{featureCamel}}.getId(), {{featureCamel}}.get{{Owner}}Id(), e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to save {{featureCamel}}", e);
        }
    }

    @Override
    public Page<{{Feature}}> findLiveBy{{Owner}}IdAndType(UUID {{ownerCamel}}Id, {{Feature}}Type type, Pageable pageable) {
        Criteria ofType = Criteria.where("type").is(type.name());
        try {
            List<{{Feature}}> rows = repository.selectOwnedByCriteria({{ownerCamel}}Id, ofType, pageable).stream()
                    .map(mapper::toDomain)
                    .toList();
            Page<{{Feature}}> page = PageableExecutionUtils.getPage(rows, pageable,
                    () -> repository.countOwnedByCriteria({{ownerCamel}}Id, ofType));
            log.debug("{{Feature}} read: {{ownerCamel}}Id={}, count={}", {{ownerCamel}}Id, rows.size());
            return page;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("{{Feature}} read failed: {{ownerCamel}}Id={}", {{ownerCamel}}Id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to list {{featureCamel}}", e);
        }
    }

    @Override
    public Optional<{{Feature}}> findLiveByIdAnd{{Owner}}Id(UUID id, UUID {{ownerCamel}}Id) {
        try {
            Optional<{{Feature}}> found = repository.findLiveByIdAndOwner(id, {{ownerCamel}}Id).map(mapper::toDomain);
            log.debug("{{Feature}} read: id={}, found={}", id, found.isPresent());
            return found;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("{{Feature}} read failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read {{featureCamel}}", e);
        }
    }

    /**
     * A write the database refused by a constraint (accepted: P17): logged by the constraint's
     * name and ids only. The driver's exception is dropped, not wrapped: its message carries the
     * row's values ({@code Key (column)=(value)}).
     */
    private AppException refused({{Feature}} {{featureCamel}}, DataAccessException e) {
        log.warn("{{Feature}} insert refused: constraint={}, id={}, {{ownerCamel}}Id={}",
                ErrorCodes.constraintName(e), {{featureCamel}}.getId(), {{featureCamel}}.get{{Owner}}Id());
        return new AppException(ErrorCode.CONFLICT);
    }
}
