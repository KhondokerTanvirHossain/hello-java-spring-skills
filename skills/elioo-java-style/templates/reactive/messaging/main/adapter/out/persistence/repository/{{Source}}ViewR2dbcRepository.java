package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.UUID;

import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Source}}ViewEntity;

import reactor.core.publisher.Mono;

/**
 * The {{Source}} copy's R2DBC repository (GUIDE §9, §16, accepted: P50).
 *
 * <p>Extends the Spring Data marker {@link Repository}, not {@code GenericRepository}: a copy is not
 * a {@code BaseEntity} and is never saved. Its writes are the version-conditional statements of
 * {@link {{Source}}ViewR2dbcRepositoryCustom}; its reads name {@code deleted = false}. No logging in
 * repository interfaces.
 */
public interface {{Source}}ViewR2dbcRepository extends Repository<{{Source}}ViewEntity, UUID>,
        {{Source}}ViewR2dbcRepositoryCustom {

    @Query("""
            SELECT * FROM {{schema}}.{{source_table}}_view
            WHERE id = :id
              AND deleted = false
            """)
    Mono<{{Source}}ViewEntity> findLiveById(@Param("id") UUID id);
}
