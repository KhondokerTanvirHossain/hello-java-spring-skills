package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Source}}ViewEntity;

/**
 * The {{Source}} copy's Spring Data JDBC repository (GUIDE §9, §16, accepted: P50).
 *
 * <p>Extends the Spring Data marker {@link Repository}, not {@code GenericRepository}: a copy is not
 * a {@code BaseEntity} and is never saved. Its writes are the version-conditional statements of
 * {@link {{Source}}ViewJdbcRepositoryCustom}; its reads name {@code deleted = false} and the schema.
 * No logging in repository interfaces.
 */
public interface {{Source}}ViewJdbcRepository extends Repository<{{Source}}ViewEntity, UUID>,
        {{Source}}ViewJdbcRepositoryCustom {

    @Query("""
            SELECT * FROM {{schema}}.{{source_table}}_view
            WHERE id = :id
              AND deleted = false
            """)
    Optional<{{Source}}ViewEntity> findLiveById(@Param("id") UUID id);
}
