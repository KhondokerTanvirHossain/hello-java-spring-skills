package {{root}}.core.base;

import java.lang.reflect.Field;
import java.util.Map;

import org.springframework.data.domain.Pageable;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.Query;
import org.springframework.data.relational.core.query.Update;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The one implementation of {@link GenericRepositoryCustom} (GUIDE §9). A repository's
 * {@code {Name}Impl} fragment extends it and passes its entity class.
 *
 * <p>Every read is scoped to live rows when the entity has a {@code deletedAt} field. Updates
 * resolve each key through the entity mapping, so no caller-supplied text reaches the SQL, and
 * only a live row is updated. Queries go through {@link R2dbcEntityTemplate} with bound values.
 */
public abstract class BaseRepositoryCustomImpl<T extends BaseEntity> implements GenericRepositoryCustom<T> {

    private static final String ID = "id";
    private static final String SOFT_DELETE_FIELD = "deletedAt";

    private final R2dbcEntityTemplate entityTemplate;
    private final Class<T> entityClass;
    private final RelationalPersistentEntity<?> mapping;
    private final boolean softDeletable;

    protected BaseRepositoryCustomImpl(R2dbcEntityTemplate entityTemplate, Class<T> entityClass) {
        this.entityTemplate = entityTemplate;
        this.entityClass = entityClass;
        this.mapping = entityTemplate.getConverter().getMappingContext().getRequiredPersistentEntity(entityClass);
        this.softDeletable = hasField(entityClass, SOFT_DELETE_FIELD);
    }

    @Override
    public Mono<T> findLiveById(String id) {
        return entityTemplate.selectOne(Query.query(liveOnly(Criteria.where(ID).is(id))), entityClass);
    }

    @Override
    public Flux<T> selectByCriteria(Criteria criteria, Pageable pageable) {
        Query query = Query.query(liveOnly(criteria))
            .sort(pageable.getSort())
            .offset(pageable.getOffset())
            .limit(pageable.getPageSize());
        return entityTemplate.select(query, entityClass);
    }

    @Override
    public Flux<T> selectByCriteria(Criteria criteria) {
        return entityTemplate.select(Query.query(liveOnly(criteria)), entityClass);
    }

    @Override
    public Mono<Long> countByCriteria(Criteria criteria) {
        return entityTemplate.count(Query.query(liveOnly(criteria)), entityClass);
    }

    @Override
    public Mono<T> update(String id, Map<String, Object> fields) {
        if (fields.isEmpty()) {
            return findLiveById(id)
                .switchIfEmpty(Mono.error(new AppException(ErrorCode.NOT_FOUND, "id=" + id)));
        }
        return Mono.fromCallable(() -> toUpdate(fields))
            .flatMap(update -> entityTemplate.update(entityClass)
                .matching(Query.query(liveOnly(Criteria.where(ID).is(id))))
                .apply(update))
            .flatMap(rows -> rows == 0
                ? Mono.<T>error(new AppException(ErrorCode.NOT_FOUND, "id=" + id))
                // Read back without the live filter: a soft delete has just made the row not live.
                : entityTemplate.selectOne(Query.query(Criteria.where(ID).is(id)), entityClass));
    }

    /** Every key must be a mapped property of the entity, and never the id. */
    private Update toUpdate(Map<String, Object> fields) {
        Update update = null;
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            RelationalPersistentProperty property = mapping.getPersistentProperty(entry.getKey());
            if (property == null || property.isIdProperty()) {
                throw new AppException(ErrorCode.FIELD_INVALID, entry.getKey());
            }
            update = update == null
                ? Update.update(property.getName(), entry.getValue())
                : update.set(property.getName(), entry.getValue());
        }
        return update;
    }

    private Criteria liveOnly(Criteria criteria) {
        if (!softDeletable) {
            return criteria;
        }
        Criteria live = Criteria.where(SOFT_DELETE_FIELD).isNull();
        return criteria == null || criteria.isEmpty() ? live : criteria.and(live);
    }

    private static boolean hasField(Class<?> type, String name) {
        for (Field field : type.getDeclaredFields()) {
            if (name.equals(field.getName())) {
                return true;
            }
        }
        return false;
    }
}
