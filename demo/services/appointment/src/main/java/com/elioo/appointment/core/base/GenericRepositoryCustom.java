package com.elioo.appointment.core.base;

import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.relational.core.query.Criteria;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Live-row reads and by-id updates shared by every repository (GUIDE §9). Implemented once in
 * {@link BaseRepositoryCustomImpl}.
 */
public interface GenericRepositoryCustom<T> {

    /** The row with this id, if it is not soft-deleted. */
    Mono<T> findLiveById(UUID id);

    /** Live rows matching the criteria, one page, sorted by the pageable. */
    Flux<T> selectByCriteria(Criteria criteria, Pageable pageable);

    /** Live rows matching the criteria. */
    Flux<T> selectByCriteria(Criteria criteria);

    /** Number of live rows matching the criteria. */
    Mono<Long> countByCriteria(Criteria criteria);

    /**
     * Sets the given entity properties on the live row with this id and returns the row after
     * the update. Keys are entity property names ({@code deletedAt}, not {@code deleted_at});
     * an unknown key or the id fails with {@code FIELD_INVALID}; no live row fails with
     * {@code NOT_FOUND}. A soft delete is {@code update(id, Map.of("deletedAt", now, ...))}.
     */
    Mono<T> update(UUID id, Map<String, Object> fields);
}
