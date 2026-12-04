package {{root}}.core.base;

import java.time.Instant;
import java.time.temporal.TemporalAccessor;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedBy;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.domain.Sort;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.r2dbc.dialect.PostgresDialect;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.Query;
import org.springframework.data.relational.core.query.Update;
import org.springframework.data.relational.core.sql.IdentifierProcessing;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;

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
 * only a live row is updated. An update goes around Spring Data's auditing, so it stamps the
 * {@code @LastModifiedDate} and {@code @LastModifiedBy} columns itself, from the same providers,
 * and refuses an audit column as a key (decided: D11). A sort property is resolved through the
 * entity mapping before any SQL is built. Queries go through
 * {@link R2dbcEntityTemplate} with bound values.
 *
 * <p>{@link #findByIdForUpdate} locks the row first and reads it after, inside the caller's transaction.
 */
public abstract class BaseRepositoryCustomImpl<T extends BaseEntity> implements GenericRepositoryCustom<T> {

    protected static final String ID = "id";
    private static final String SOFT_DELETE_FIELD = "deletedAt";
    /** PostgreSQL is the service's database (GUIDE §9): its identifier rules, as Spring Data applies them. */
    private static final IdentifierProcessing IDENTIFIERS = PostgresDialect.INSTANCE.getIdentifierProcessing();

    private final R2dbcEntityTemplate entityTemplate;
    private final Class<T> entityClass;
    private final DateTimeProvider dateTimeProvider;
    private final ReactiveAuditorAware<String> auditor;
    private final RelationalPersistentEntity<?> mapping;
    private final boolean softDeletable;

    protected BaseRepositoryCustomImpl(R2dbcEntityTemplate entityTemplate, Class<T> entityClass,
                                       DateTimeProvider dateTimeProvider, ReactiveAuditorAware<String> auditor) {
        this.entityTemplate = entityTemplate;
        this.entityClass = entityClass;
        this.dateTimeProvider = dateTimeProvider;
        this.auditor = auditor;
        this.mapping = entityTemplate.getConverter().getMappingContext().getRequiredPersistentEntity(entityClass);
        // Through the mapping, so a deletedAt inherited from a base class counts too.
        this.softDeletable = mapping.getPersistentProperty(SOFT_DELETE_FIELD) != null;
    }

    @Override
    public Mono<T> findLiveById(UUID id) {
        return selectOneLive(Criteria.where(ID).is(id));
    }

    @Override
    public Mono<T> findByIdForUpdate(UUID id) {
        return lockThenRead("findByIdForUpdate", id, null, null);
    }

    /**
     * The locking read behind {@link #findByIdForUpdate}: errors outside a transaction, locks the live
     * row with one {@code SELECT id … FOR UPDATE} on the template's {@link DatabaseClient}, which joins
     * the reactive transaction (table and columns from the mapping, values bound), then reads it
     * through the live read in the same transaction, so a writer that waited on the lock reads the
     * values the first writer committed. {@code ownerProperty} is null for a row with no owner.
     */
    protected Mono<T> lockThenRead(String method, UUID id, String ownerProperty, UUID ownerId) {
        Criteria match = ownerProperty == null
            ? Criteria.where(ID).is(id)
            : Criteria.where(ID).is(id).and(ownerProperty).is(ownerId);
        // A transaction context is not a transaction (PROPAGATION_SUPPORTS, NOT_SUPPORTED): ask for an actual one.
        return TransactionSynchronizationManager.forCurrentTransaction()
            .onErrorMap(NoTransactionException.class, e -> noTransaction(method))
            .filter(TransactionSynchronizationManager::isActualTransactionActive)
            .switchIfEmpty(Mono.error(() -> noTransaction(method)))
            .then(Mono.defer(() -> lockRow(id, ownerProperty, ownerId)))
            .flatMap(locked -> selectOneLive(match));
    }

    private static IllegalStateException noTransaction(String method) {
        return new IllegalStateException(method + " needs a transaction: the lock ends with it");
    }

    /** Emits once when the live row is locked, and is empty when no live row matches. */
    private Mono<Boolean> lockRow(UUID id, String ownerProperty, UUID ownerId) {
        StringBuilder sql = new StringBuilder("SELECT ").append(column(mapping.getRequiredIdProperty()))
            .append(" FROM ").append(mapping.getQualifiedTableName().toSql(IDENTIFIERS))
            .append(" WHERE ").append(column(mapping.getRequiredIdProperty())).append(" = :id");
        if (ownerProperty != null) {
            sql.append(" AND ").append(column(mapping.getRequiredPersistentProperty(ownerProperty))).append(" = :owner");
        }
        if (softDeletable) {
            sql.append(" AND ").append(column(mapping.getRequiredPersistentProperty(SOFT_DELETE_FIELD))).append(" IS NULL");
        }
        DatabaseClient.GenericExecuteSpec spec = entityTemplate.getDatabaseClient()
            .sql(sql.append(" FOR UPDATE").toString())
            .bind("id", id);
        if (ownerProperty != null) {
            spec = spec.bind("owner", ownerId);
        }
        return spec.fetch().first().map(row -> Boolean.TRUE);
    }

    private static String column(RelationalPersistentProperty property) {
        return property.getColumnName().toSql(IDENTIFIERS);
    }

    /** The one live row matching the criteria, if any. */
    protected Mono<T> selectOneLive(Criteria criteria) {
        return entityTemplate.selectOne(Query.query(liveOnly(criteria)), entityClass);
    }

    @Override
    public Flux<T> selectByCriteria(Criteria criteria, Pageable pageable) {
        return Mono.fromCallable(() -> Query.query(liveOnly(criteria)).sort(mapped(pageable.getSort())))
            .map(query -> pageable.isPaged() ? query.offset(pageable.getOffset()).limit(pageable.getPageSize()) : query)
            .flatMapMany(query -> entityTemplate.select(query, entityClass));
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
    public Mono<T> update(UUID id, Map<String, Object> fields) {
        return updateMatching(Criteria.where(ID).is(id), id, fields);
    }

    /**
     * The update behind {@link #update}: {@code match} picks the live row (the id, and for an owned
     * row its owner too); no live row matching is {@code NOT_FOUND}.
     */
    protected Mono<T> updateMatching(Criteria match, UUID id, Map<String, Object> fields) {
        if (fields.isEmpty()) {
            return entityTemplate.selectOne(Query.query(liveOnly(match)), entityClass)
                .switchIfEmpty(Mono.error(new AppException(ErrorCode.NOT_FOUND, "id=" + id)));
        }
        return Mono.fromCallable(() -> toUpdate(fields))
            .flatMap(update -> auditor.getCurrentAuditor()
                .defaultIfEmpty("system")
                .map(actor -> stamped(update, actor)))
            .flatMap(update -> entityTemplate.update(entityClass)
                .matching(Query.query(liveOnly(match)))
                .apply(update))
            .flatMap(rows -> rows == 0
                ? Mono.<T>error(new AppException(ErrorCode.NOT_FOUND, "id=" + id))
                // Read back without the live filter: a soft delete has just made the row not live.
                : entityTemplate.selectOne(Query.query(Criteria.where(ID).is(id)), entityClass));
    }

    /** Every key must be a mapped property of the entity, never the id and never an audit column. */
    private Update toUpdate(Map<String, Object> fields) {
        Update update = null;
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            RelationalPersistentProperty property = mapping.getPersistentProperty(entry.getKey());
            if (property == null || property.isIdProperty() || isAuditColumn(property)) {
                throw new AppException(ErrorCode.FIELD_INVALID, entry.getKey());
            }
            update = update == null
                ? Update.update(property.getName(), entry.getValue())
                : update.set(property.getName(), entry.getValue());
        }
        return update;
    }

    /** Sets the {@code @LastModifiedDate} and {@code @LastModifiedBy} columns the entity has. */
    private Update stamped(Update update, String actor) {
        Update result = update;
        for (RelationalPersistentProperty property : mapping) {
            if (property.isAnnotationPresent(LastModifiedDate.class)) {
                result = result.set(property.getName(), now());
            } else if (property.isAnnotationPresent(LastModifiedBy.class)) {
                result = result.set(property.getName(), actor);
            }
        }
        return result;
    }

    /**
     * {@code sort} with every property checked against the entity mapping: a name the entity does
     * not map (a column name, a typo, any text from a request) is {@code FIELD_INVALID} naming it,
     * before any SQL is built.
     */
    private Sort mapped(Sort sort) {
        for (Sort.Order order : sort) {
            if (mapping.getPersistentProperty(order.getProperty()) == null) {
                throw new AppException(ErrorCode.FIELD_INVALID, order.getProperty());
            }
        }
        return sort;
    }

    private Instant now() {
        TemporalAccessor now = dateTimeProvider.getNow()
            .orElseThrow(() -> new IllegalStateException("DateTimeProvider gave no time"));
        return Instant.from(now);
    }

    private static boolean isAuditColumn(RelationalPersistentProperty property) {
        return property.isAnnotationPresent(CreatedBy.class) || property.isAnnotationPresent(CreatedDate.class)
            || property.isAnnotationPresent(LastModifiedBy.class) || property.isAnnotationPresent(LastModifiedDate.class);
    }

    /** The entity's mapping, for subclasses that resolve a property by name. */
    protected RelationalPersistentEntity<?> mapping() {
        return mapping;
    }

    /** {@code criteria} limited to live rows (when the entity is soft-deletable). */
    protected Criteria liveOnly(Criteria criteria) {
        if (!softDeletable) {
            return criteria;
        }
        Criteria live = Criteria.where(SOFT_DELETE_FIELD).isNull();
        // Live first: and(criteria) nests the caller's whole chain as one group, so an OR inside it
        // cannot escape the filter. criteria.and(live) would render "a OR b AND deleted_at IS NULL".
        return criteria == null || criteria.isEmpty() ? live : live.and(criteria);
    }
}
