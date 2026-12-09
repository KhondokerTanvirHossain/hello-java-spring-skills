package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.repository.Repository;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Ref}}Entity;

/**
 * The {{Ref}} reference data's Spring Data JDBC repository (GUIDE §9, §10, P51).
 *
 * <p>Extends the Spring Data marker {@link Repository}, not {@code GenericRepository}: a ref entity is read only, so
 * there is no save, update or delete to inherit (ArchUnit {@code ref_entities_are_read_only}). No logging in
 * repository interfaces.
 */
public interface {{Ref}}JdbcRepository extends Repository<{{Ref}}Entity, UUID> {

    Optional<{{Ref}}Entity> findByCode(String code);
}
