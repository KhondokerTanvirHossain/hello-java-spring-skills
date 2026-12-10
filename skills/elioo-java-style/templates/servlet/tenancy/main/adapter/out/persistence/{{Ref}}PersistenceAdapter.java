package {{root}}.{{feature}}.adapter.out.persistence;

import java.util.Optional;

import org.springframework.stereotype.Component;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.out.persistence.repository.{{Ref}}JdbcRepository;
import {{root}}.{{feature}}.application.port.out.{{Ref}}ReadPort;
import {{root}}.{{feature}}.application.port.out.dto.{{Ref}}View;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Spring Data JDBC read adapter for the {{Ref}} reference data (GUIDE §9, §10, P51).
 *
 * <p>Runs in the caller's tenant transaction: the tenant's role reads {@code ref} through {@code ref_reader}.
 * Any failure becomes {@code AppException(DATABASE_ERROR)} with the cause attached, logged here, once, with the stack
 * trace; an {@code AppException} passes through as it is. Reads log whether a row was found, never its values.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Ref}}PersistenceAdapter implements {{Ref}}ReadPort {

    private final {{Ref}}JdbcRepository repository;

    @Override
    public Optional<{{Ref}}View> findByCode(String code) {
        try {
            Optional<{{Ref}}View> found = repository.findByCode(code)
                    .map(entity -> new {{Ref}}View(entity.id(), entity.code(), entity.label()));
            log.debug("{{Ref}} read: found={}", found.isPresent());
            return found;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("{{Ref}} read failed", e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read the {{refCamel}}", e);
        }
    }
}
