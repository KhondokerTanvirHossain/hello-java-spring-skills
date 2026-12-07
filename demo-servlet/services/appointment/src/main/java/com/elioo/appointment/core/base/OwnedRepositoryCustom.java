package com.elioo.appointment.core.base;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.relational.core.query.Criteria;

/**
 * Reads and writes of an owned row, every one with its owner (GUIDE §9, accepted: P21). Another
 * owner's id reads as empty and updates as {@code NOT_FOUND}: the service answers 404 either way.
 */
public interface OwnedRepositoryCustom<T extends OwnedEntity> {

    /** The live row with this id, if it belongs to this owner. */
    Optional<T> findLiveByIdAndOwner(UUID id, UUID ownerId);

    /**
     * {@code findByIdForUpdate} for this owner's row only: another owner's id reads as empty, with no
     * lock taken on it. Refuses to run outside a transaction ({@code IllegalStateException}).
     */
    Optional<T> findOwnedForUpdate(UUID id, UUID ownerId);

    /** This owner's live rows matching the criteria, one page, sorted by the pageable. */
    List<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria, Pageable pageable);

    /** This owner's live rows matching the criteria. */
    List<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria);

    /** Number of this owner's live rows matching the criteria. */
    long countOwnedByCriteria(UUID ownerId, Criteria criteria);

    /**
     * Every owner's live rows matching the criteria, one page, sorted by the pageable (accepted: P40).
     * For a non-owner role's use case only; the port method that wraps it says so in its name.
     */
    List<T> selectAcrossOwnersByCriteria(Criteria criteria, Pageable pageable);

    /** Number of every owner's live rows matching the criteria (accepted: P40). */
    long countAcrossOwnersByCriteria(Criteria criteria);

    /**
     * {@code update(id, fields)} for this owner's row only; the owner column itself is refused as a
     * key ({@code FIELD_INVALID}), so a row cannot be moved to another owner.
     */
    T updateOwned(UUID id, UUID ownerId, Map<String, Object> fields);
}
