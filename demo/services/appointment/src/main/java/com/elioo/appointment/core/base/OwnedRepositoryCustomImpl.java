package com.elioo.appointment.core.base;

import java.util.Map;
import java.util.UUID;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.relational.core.query.Criteria;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The one implementation of {@link OwnedRepositoryCustom} (GUIDE §9, accepted: P21). An owned
 * entity's {@code {Name}Impl} fragment extends it and names the entity's owner property
 * ({@code "patientId"}); a name the entity does not map fails at startup.
 */
public abstract class OwnedRepositoryCustomImpl<T extends OwnedEntity> extends BaseRepositoryCustomImpl<T>
        implements OwnedRepositoryCustom<T> {

    private final String ownerProperty;

    protected OwnedRepositoryCustomImpl(R2dbcEntityTemplate entityTemplate, Class<T> entityClass, String ownerProperty,
                                        DateTimeProvider dateTimeProvider, ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, entityClass, dateTimeProvider, auditor);
        this.ownerProperty = mapping().getRequiredPersistentProperty(ownerProperty).getName();
    }

    @Override
    public Mono<T> findLiveByIdAndOwner(UUID id, UUID ownerId) {
        return selectOneLive(Criteria.where(ID).is(id).and(ownerProperty).is(ownerId));
    }

    @Override
    public Mono<T> findOwnedForUpdate(UUID id, UUID ownerId) {
        return lockThenRead("findOwnedForUpdate", id, ownerProperty, ownerId);
    }

    @Override
    public Flux<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria, Pageable pageable) {
        return selectByCriteria(owned(ownerId, criteria), pageable);
    }

    @Override
    public Flux<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria) {
        return selectByCriteria(owned(ownerId, criteria));
    }

    @Override
    public Mono<Long> countOwnedByCriteria(UUID ownerId, Criteria criteria) {
        return countByCriteria(owned(ownerId, criteria));
    }

    @Override
    public Flux<T> selectAcrossOwnersByCriteria(Criteria criteria, Pageable pageable) {
        return selectByCriteria(criteria, pageable);
    }

    @Override
    public Mono<Long> countAcrossOwnersByCriteria(Criteria criteria) {
        return countByCriteria(criteria);
    }

    @Override
    public Mono<T> updateOwned(UUID id, UUID ownerId, Map<String, Object> fields) {
        if (fields.containsKey(ownerProperty)) {
            return Mono.error(new AppException(ErrorCode.FIELD_INVALID, ownerProperty));
        }
        return updateMatching(Criteria.where(ID).is(id).and(ownerProperty).is(ownerId), id, fields);
    }

    private Criteria owned(UUID ownerId, Criteria criteria) {
        Criteria owner = Criteria.where(ownerProperty).is(ownerId);
        return criteria == null || criteria.isEmpty() ? owner : owner.and(criteria);
    }
}
