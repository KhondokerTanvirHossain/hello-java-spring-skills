package {{root}}.{{feature}}.adapter.out.persistence;

import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.out.persistence.mapper.{{Source}}ViewEntityMapper;
import {{root}}.{{feature}}.adapter.out.persistence.repository.{{Source}}ViewJdbcRepository;
import {{root}}.{{feature}}.application.port.out.{{Source}}ViewPort;
import {{root}}.{{feature}}.domain.{{Source}}View;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Spring Data JDBC persistence adapter for the {{Source}} copy (GUIDE §9, §16, accepted: P50).
 *
 * <p>A constraint violation becomes {@code AppException(CONFLICT)}, logged by constraint name
 * without the driver's exception (P17): the listener dead-letters the event, it is not an outage.
 * Every other failure becomes {@code AppException(DATABASE_ERROR)} with the cause attached, logged
 * here, once, with the stack trace: the listener pauses and retries it in place. A bug here is
 * treated as an outage on purpose (GUIDE §16): a stalled partition raises an alert, while an outage
 * taken for poison would dead-letter real data. An
 * {@code AppException} passes through as it is. Writes and reads log ids at DEBUG, never values.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Source}}ViewPersistenceAdapter implements {{Source}}ViewPort {

    private final {{Source}}ViewJdbcRepository repository;
    private final {{Source}}ViewEntityMapper mapper;

    @Override
    public boolean upsert({{Source}}View view) {
        return written("upsert", view.getId(), () -> repository.upsert(mapper.toEntity(view)));
    }

    @Override
    public boolean markDeleted(UUID id, long version) {
        return written("mark deleted", id, () -> repository.markDeleted(id, version));
    }

    @Override
    public boolean removeTombstoned(UUID id) {
        return written("remove", id, () -> repository.removeTombstoned(id));
    }

    @Override
    public Optional<{{Source}}View> findLiveById(UUID id) {
        try {
            Optional<{{Source}}View> found = repository.findLiveById(id).map(mapper::toDomain);
            log.debug("{{Source}} copy read: id={}, found={}", id, found.isPresent());
            return found;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("{{Source}} copy read failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read the {{sourceCamel}} copy", e);
        }
    }

    /** One write, its answer logged and its failure mapped as the class comment says. */
    private boolean written(String write, UUID id, BooleanSupplier statement) {
        try {
            boolean changed = statement.getAsBoolean();
            log.debug("{{Source}} copy {}: id={}, changed={}", write, id, changed);
            return changed;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            if (e instanceof DataAccessException dataAccess && dataAccess.contains(DataIntegrityViolationException.class)) {
                throw refused(write, id, dataAccess);
            }
            log.error("{{Source}} copy {} failed: id={}", write, id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to write the {{sourceCamel}} copy", e);
        }
    }

    /**
     * A write the database refused by a constraint (accepted: P17): logged by the constraint's name
     * and the id only. The driver's exception is dropped, not wrapped: its message carries the row's
     * values.
     */
    private AppException refused(String write, UUID id, DataAccessException e) {
        log.warn("{{Source}} copy {} refused: constraint={}, id={}", write, ErrorCodes.constraintName(e), id);
        return new AppException(ErrorCode.CONFLICT);
    }
}
