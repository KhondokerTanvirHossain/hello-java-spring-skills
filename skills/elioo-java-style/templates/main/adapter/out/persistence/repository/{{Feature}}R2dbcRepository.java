package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.UUID;

import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.query.Param;

import {{root}}.core.base.OwnedRepository;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;

import reactor.core.publisher.Flux;

/**
 * {{Feature}} R2DBC repository.
 *
 * <p>{@link OwnedRepository} supplies save, findLiveByIdAndOwner, selectOwnedByCriteria,
 * countOwnedByCriteria and updateOwned, all scoped to live rows and to the owner (accepted: P21).
 * Add only the queries criteria cannot express; every one filters by the owner and
 * {@code deleted_at IS NULL}. No logging in repository interfaces.
 */
public interface {{Feature}}R2dbcRepository extends OwnedRepository<{{Feature}}Entity> {

    @Query("""
            SELECT * FROM {{schema}}.{{table}}
            WHERE {{owner_table}}_id = :{{ownerCamel}}Id
              AND type = :type
              AND deleted_at IS NULL
            ORDER BY created_at DESC
            """)
    Flux<{{Feature}}Entity> findLiveBy{{Owner}}IdAndType(
            @Param("{{ownerCamel}}Id") UUID {{ownerCamel}}Id,
            @Param("type") String type
    );
}
