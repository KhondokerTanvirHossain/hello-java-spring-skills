package com.elioo.appointment.core.base;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.relational.core.query.Criteria;

/**
 * Live-row reads and by-id updates shared by every repository (GUIDE §9). Implemented once in
 * {@link BaseRepositoryCustomImpl}.
 */
public interface GenericRepositoryCustom<T> {

    /** The row with this id, if it is not soft-deleted. */
    Optional<T> findLiveById(UUID id);

    /**
     * The live row with this id, read after locking it ({@code SELECT … FOR UPDATE}); the lock holds
     * until the transaction ends, so a second writer waits and then reads this writer's values.
     * Refuses to run outside a transaction ({@code IllegalStateException}), where there is no lock to hold.
     */
    Optional<T> findByIdForUpdate(UUID id);

    /**
     * Live rows matching the criteria, one page, sorted by the pageable. A sort property the
     * entity does not map fails with {@code FIELD_INVALID}, before any SQL is built.
     */
    List<T> selectByCriteria(Criteria criteria, Pageable pageable);

    /** Live rows matching the criteria. */
    List<T> selectByCriteria(Criteria criteria);

    /** Number of live rows matching the criteria. */
    long countByCriteria(Criteria criteria);

    /**
     * Sets the given entity properties on the live row with this id and returns the row after
     * the update. Keys are entity property names ({@code deletedAt}, not {@code deleted_at});
     * an unknown key, the id or an audit column fails with {@code FIELD_INVALID}; no live row
     * fails with {@code NOT_FOUND}. A soft delete is {@code update(id, Map.of("deletedAt", now, ...))}.
     */
    T update(UUID id, Map<String, Object> fields);
}
