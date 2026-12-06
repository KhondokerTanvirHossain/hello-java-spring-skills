package com.elioo.appointment.core.base;

import java.sql.SQLType;
import java.time.Instant;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedBy;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.dialect.JdbcPostgresDialect;
import org.springframework.data.jdbc.core.mapping.JdbcValue;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.CriteriaDefinition.Combinator;
import org.springframework.data.relational.core.query.CriteriaDefinition.Comparator;
import org.springframework.data.relational.core.query.Query;
import org.springframework.data.relational.core.sql.IdentifierProcessing;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * The one implementation of {@link GenericRepositoryCustom} (GUIDE §9). A repository's
 * {@code {Name}Impl} fragment extends it and passes its entity class.
 *
 * <p>Every read is scoped to live rows when the entity has a {@code deletedAt} field, and goes
 * through {@link JdbcAggregateTemplate} with a {@link Query} and bound values. A sort property is
 * resolved through the entity mapping before any SQL is built.
 *
 * <p>{@code JdbcAggregateTemplate} has no partial update, so {@link #update} builds its
 * {@code UPDATE} with {@link JdbcClient}: the table and every column come from the entity mapping,
 * quoted as Spring Data JDBC quotes them on PostgreSQL, never from a caller's text; every value is
 * bound. Only a live row is updated. The update goes around Spring Data's auditing, so it stamps
 * the {@code @LastModifiedDate} and {@code @LastModifiedBy} columns itself, from the same
 * providers, and refuses an audit column as a key (decided: D11).
 *
 * <p>For a {@link PublishedEntity} every {@code UPDATE} also sets {@code version = version + 1} in
 * the same statement, and {@code version} is refused as a key: it is a publish counter, not
 * {@code @Version} (P50).
 *
 * <p>{@link #findByIdForUpdate} locks the row first and reads it after, inside the caller's transaction.
 */
public abstract class BaseRepositoryCustomImpl<T extends BaseEntity> implements GenericRepositoryCustom<T> {

    protected static final String ID = "id";
    private static final String SOFT_DELETE_FIELD = "deletedAt";
    private static final String VERSION_FIELD = "version";
    private static final String SYSTEM = "system";
    /** PostgreSQL is the service's database (GUIDE §9): its identifier rules, as Spring Data JDBC applies them. */
    private static final IdentifierProcessing IDENTIFIERS = JdbcPostgresDialect.INSTANCE.getIdentifierProcessing();

    private final JdbcAggregateTemplate template;
    private final JdbcClient jdbcClient;
    private final JdbcConverter converter;
    private final Class<T> entityClass;
    private final DateTimeProvider dateTimeProvider;
    private final AuditorAware<String> auditor;
    private final RelationalPersistentEntity<?> mapping;
    private final RelationalPersistentProperty softDelete;
    /** The publish counter of a {@link PublishedEntity}; null for any other entity. */
    private final RelationalPersistentProperty publishCounter;

    protected BaseRepositoryCustomImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient, Class<T> entityClass,
                                       DateTimeProvider dateTimeProvider, AuditorAware<String> auditor) {
        this.template = template;
        this.jdbcClient = jdbcClient;
        this.converter = template.getConverter();
        this.entityClass = entityClass;
        this.dateTimeProvider = dateTimeProvider;
        this.auditor = auditor;
        this.mapping = converter.getMappingContext().getRequiredPersistentEntity(entityClass);
        // Through the mapping, so a deletedAt inherited from a base class counts too.
        this.softDelete = mapping.getPersistentProperty(SOFT_DELETE_FIELD);
        this.publishCounter = PublishedEntity.class.isAssignableFrom(entityClass)
            ? mapping.getRequiredPersistentProperty(VERSION_FIELD)
            : null;
    }

    @Override
    public Optional<T> findLiveById(UUID id) {
        return selectOneLive(Criteria.where(ID).is(id));
    }

    @Override
    public Optional<T> findByIdForUpdate(UUID id) {
        return lockThenRead(Criteria.where(ID).is(id), "findByIdForUpdate");
    }

    /**
     * The locking read behind {@link #findByIdForUpdate}: refuses outside a transaction, locks the
     * live row {@code match} picks with one {@code SELECT id … FOR UPDATE} (table and columns from the
     * mapping, values bound), then reads it through the live read in the same transaction, so a
     * writer that waited on the lock reads the values the first writer committed.
     */
    protected Optional<T> lockThenRead(Criteria match, String method) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(method + " needs a transaction: the lock ends with it");
        }
        MapSqlParameterSource params = new MapSqlParameterSource();
        String sql = "SELECT " + column(mapping.getRequiredIdProperty())
            + " FROM " + mapping.getQualifiedTableName().toSql(IDENTIFIERS)
            + " WHERE " + where(match, params) + " FOR UPDATE";
        boolean locked = !jdbcClient.sql(sql).paramSource(params).query((rs, row) -> row).list().isEmpty();
        return locked ? selectOneLive(match) : Optional.empty();
    }

    /** The one live row matching the criteria, if any. */
    protected Optional<T> selectOneLive(Criteria criteria) {
        return template.findOne(Query.query(liveOnly(criteria)), entityClass);
    }

    @Override
    public List<T> selectByCriteria(Criteria criteria, Pageable pageable) {
        Query query = Query.query(liveOnly(criteria)).sort(mapped(pageable.getSort()));
        if (pageable.isPaged()) {
            query = query.offset(pageable.getOffset()).limit(pageable.getPageSize());
        }
        return template.findAll(query, entityClass);
    }

    @Override
    public List<T> selectByCriteria(Criteria criteria) {
        return template.findAll(Query.query(liveOnly(criteria)), entityClass);
    }

    @Override
    public long countByCriteria(Criteria criteria) {
        return template.count(Query.query(liveOnly(criteria)), entityClass);
    }

    @Override
    public T update(UUID id, Map<String, Object> fields) {
        return updateMatching(Criteria.where(ID).is(id), id, fields);
    }

    /**
     * The update behind {@link #update}: {@code match} picks the live row (the id, and for an owned
     * row its owner too, each {@code property = value}, joined with AND); no live row matching is
     * {@code NOT_FOUND}.
     */
    protected T updateMatching(Criteria match, UUID id, Map<String, Object> fields) {
        if (fields.isEmpty()) {
            return selectOneLive(match).orElseThrow(() -> notFound(id));
        }
        Map<RelationalPersistentProperty, Object> values = toUpdate(fields);
        stamp(values);
        MapSqlParameterSource params = new MapSqlParameterSource();
        List<String> assignments = new ArrayList<>();
        values.forEach((property, value) -> {
            String name = "set" + assignments.size();
            bind(params, name, property, value);
            assignments.add(column(property) + " = :" + name);
        });
        if (publishCounter != null) {
            assignments.add(column(publishCounter) + " = " + column(publishCounter) + " + 1");
        }
        String sql = "UPDATE " + mapping.getQualifiedTableName().toSql(IDENTIFIERS)
            + " SET " + String.join(", ", assignments)
            + " WHERE " + where(match, params);
        if (jdbcClient.sql(sql).paramSource(params).update() == 0) {
            throw notFound(id);
        }
        // Read back without the live filter: a soft delete has just made the row not live.
        return template.findOne(Query.query(Criteria.where(ID).is(id)), entityClass).orElseThrow(() -> notFound(id));
    }

    /**
     * Every key must be a mapped property of the entity, never the id, never an audit column and
     * never a published entity's {@code version}.
     */
    private Map<RelationalPersistentProperty, Object> toUpdate(Map<String, Object> fields) {
        Map<RelationalPersistentProperty, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            RelationalPersistentProperty property = mapping.getPersistentProperty(entry.getKey());
            if (property == null || property.isIdProperty() || isAuditColumn(property)
                || property.equals(publishCounter)) {
                throw new AppException(ErrorCode.FIELD_INVALID, entry.getKey());
            }
            values.put(property, entry.getValue());
        }
        return values;
    }

    /** Sets the {@code @LastModifiedDate} and {@code @LastModifiedBy} columns the entity has. */
    private void stamp(Map<RelationalPersistentProperty, Object> values) {
        String actor = auditor.getCurrentAuditor().orElse(SYSTEM);
        for (RelationalPersistentProperty property : mapping) {
            if (property.isAnnotationPresent(LastModifiedDate.class)) {
                values.put(property, now());
            } else if (property.isAnnotationPresent(LastModifiedBy.class)) {
                values.put(property, actor);
            }
        }
    }

    /**
     * {@code match} as SQL: each {@code property = value} resolved to its column and bound, joined
     * with AND, then {@code deleted_at IS NULL}. Anything else is a programming error.
     */
    private String where(Criteria match, MapSqlParameterSource params) {
        List<String> clauses = new ArrayList<>();
        for (Criteria criteria = match; criteria != null; criteria = criteria.getPrevious()) {
            if (criteria.getComparator() == Comparator.INITIAL) {
                continue;
            }
            boolean joinedByAnd = criteria.getPrevious() == null || criteria.getPrevious().isEmpty()
                || criteria.getCombinator() == Combinator.AND;
            if (criteria.isGroup() || criteria.getColumn() == null || criteria.getComparator() != Comparator.EQ
                || criteria.isIgnoreCase() || !joinedByAnd) {
                throw new IllegalArgumentException("An update matches by property = value joined with AND: " + match);
            }
            RelationalPersistentProperty property = mapping.getRequiredPersistentProperty(criteria.getColumn().getReference());
            String name = "match" + clauses.size();
            bind(params, name, property, criteria.getValue());
            clauses.add(column(property) + " = :" + name);
        }
        if (clauses.isEmpty()) {
            throw new IllegalArgumentException("An update matches at least the id");
        }
        if (softDelete != null) {
            clauses.add(column(softDelete) + " IS NULL");
        }
        return String.join(" AND ", clauses);
    }

    /** The value as Spring Data JDBC writes this property (an {@code Instant} as a timestamp), bound by name. */
    private void bind(MapSqlParameterSource params, String name, RelationalPersistentProperty property, Object value) {
        JdbcValue jdbcValue = converter.writeJdbcValue(value, converter.getColumnType(property),
            converter.getTargetSqlType(property));
        SQLType type = jdbcValue.getJdbcType();
        if (type == null || type.getVendorTypeNumber() == null) {
            params.addValue(name, jdbcValue.getValue());
        } else {
            params.addValue(name, jdbcValue.getValue(), type.getVendorTypeNumber());
        }
    }

    private static String column(RelationalPersistentProperty property) {
        return property.getColumnName().toSql(IDENTIFIERS);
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

    private static AppException notFound(UUID id) {
        return new AppException(ErrorCode.NOT_FOUND, "id=" + id);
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
        if (softDelete == null) {
            return criteria;
        }
        Criteria live = Criteria.where(SOFT_DELETE_FIELD).isNull();
        // Live first: and(criteria) nests the caller's whole chain as one group, so an OR inside it
        // cannot escape the filter. criteria.and(live) would render "a OR b AND deleted_at IS NULL".
        return criteria == null || criteria.isEmpty() ? live : live.and(criteria);
    }
}
