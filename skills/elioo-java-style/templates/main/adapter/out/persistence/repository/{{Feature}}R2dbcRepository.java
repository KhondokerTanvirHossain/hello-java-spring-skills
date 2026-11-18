package {{root}}.{{feature}}.adapter.out.persistence.repository;

import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.query.Param;

import {{root}}.core.base.GenericRepository;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;

import reactor.core.publisher.Flux;

/**
 * {{Feature}} R2DBC repository.
 *
 * <p>{@link GenericRepository} supplies save, findLiveById, selectByCriteria, countByCriteria
 * and update(id, fields), all scoped to live rows. Add only the queries criteria cannot
 * express; every one filters {@code deleted_at IS NULL}. No logging in repository interfaces.
 */
public interface {{Feature}}R2dbcRepository extends GenericRepository<{{Feature}}Entity> {

    @Query("""
            SELECT * FROM {{schema}}.{{table}}
            WHERE {{owner_table}}_id = :{{ownerCamel}}Id
              AND type = :type
              AND deleted_at IS NULL
            ORDER BY created_at DESC
            """)
    Flux<{{Feature}}Entity> findLiveBy{{Owner}}IdAndType(
            @Param("{{ownerCamel}}Id") String {{ownerCamel}}Id,
            @Param("type") String type
    );
}
