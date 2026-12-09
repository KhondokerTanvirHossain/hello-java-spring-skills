package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.UUID;

import org.springframework.data.repository.Repository;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Ref}}Entity;

import reactor.core.publisher.Mono;

/**
 * The {{Ref}} reference data's R2DBC repository (GUIDE §9, §10, P51).
 *
 * <p>Extends the Spring Data marker {@link Repository}, not {@code GenericRepository}: a ref entity is read only, so
 * there is no save, update or delete to inherit (ArchUnit {@code ref_entities_are_read_only}). No logging in
 * repository interfaces.
 */
public interface {{Ref}}R2dbcRepository extends Repository<{{Ref}}Entity, UUID> {

    Mono<{{Ref}}Entity> findByCode(String code);
}
