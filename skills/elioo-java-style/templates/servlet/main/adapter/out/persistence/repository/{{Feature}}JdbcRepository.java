package {{root}}.{{feature}}.adapter.out.persistence.repository;

import {{root}}.core.base.OwnedRepository;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;

/**
 * {{Feature}} Spring Data JDBC repository.
 *
 * <p>{@link OwnedRepository} supplies save, findLiveByIdAndOwner, selectOwnedByCriteria (paged and
 * sorted, every sort property checked against the mapping), countOwnedByCriteria and updateOwned,
 * all scoped to live rows and to the owner (accepted: P21). Add only the queries criteria cannot
 * express ({@code org.springframework.data.jdbc.repository.query.Query}, returning a {@code List},
 * an {@code Optional} or a single value); every one filters by the owner and
 * {@code deleted_at IS NULL} and names the schema. No logging in repository interfaces.
 */
public interface {{Feature}}JdbcRepository extends OwnedRepository<{{Feature}}Entity> {
}
