package com.elioo.appointment.core.base;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * The one implementation of {@link OwnedRepositoryCustom} (GUIDE §9, accepted: P21). An owned
 * entity's {@code {Name}Impl} fragment extends it and names the entity's owner property
 * ({@code "patientId"}); a name the entity does not map fails at startup.
 */
public abstract class OwnedRepositoryCustomImpl<T extends OwnedEntity> extends BaseRepositoryCustomImpl<T>
        implements OwnedRepositoryCustom<T> {

    private final String ownerProperty;

    protected OwnedRepositoryCustomImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient, Class<T> entityClass,
                                        String ownerProperty, DateTimeProvider dateTimeProvider,
                                        AuditorAware<String> auditor) {
        super(template, jdbcClient, entityClass, dateTimeProvider, auditor);
        this.ownerProperty = mapping().getRequiredPersistentProperty(ownerProperty).getName();
    }

    @Override
    public Optional<T> findLiveByIdAndOwner(UUID id, UUID ownerId) {
        return selectOneLive(Criteria.where(ID).is(id).and(ownerProperty).is(ownerId));
    }

    @Override
    public Optional<T> findOwnedForUpdate(UUID id, UUID ownerId) {
        return lockThenRead(Criteria.where(ID).is(id).and(ownerProperty).is(ownerId), "findOwnedForUpdate");
    }

    @Override
    public List<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria, Pageable pageable) {
        return selectByCriteria(owned(ownerId, criteria), pageable);
    }

    @Override
    public List<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria) {
        return selectByCriteria(owned(ownerId, criteria));
    }

    @Override
    public long countOwnedByCriteria(UUID ownerId, Criteria criteria) {
        return countByCriteria(owned(ownerId, criteria));
    }

    @Override
    public List<T> selectAcrossOwnersByCriteria(Criteria criteria, Pageable pageable) {
        return selectByCriteria(criteria, pageable);
    }

    @Override
    public long countAcrossOwnersByCriteria(Criteria criteria) {
        return countByCriteria(criteria);
    }

    @Override
    public T updateOwned(UUID id, UUID ownerId, Map<String, Object> fields) {
        if (fields.containsKey(ownerProperty)) {
            throw new AppException(ErrorCode.FIELD_INVALID, ownerProperty);
        }
        return updateMatching(Criteria.where(ID).is(id).and(ownerProperty).is(ownerId), id, fields);
    }

    private Criteria owned(UUID ownerId, Criteria criteria) {
        Criteria owner = Criteria.where(ownerProperty).is(ownerId);
        return criteria == null || criteria.isEmpty() ? owner : owner.and(criteria);
    }
}
