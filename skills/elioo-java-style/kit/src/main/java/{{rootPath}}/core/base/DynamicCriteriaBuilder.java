package {{root}}.core.base;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.query.Criteria;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

/**
 * Builds read criteria from request filters (GUIDE §9). Every key must be a persistent property
 * of the entity (inherited ones included, transient ones refused); anything else fails with
 * {@code FIELD_INVALID}, so a filter name never reaches the query unchecked. Values are
 * converted to the property's type and bound.
 */
public final class DynamicCriteriaBuilder {

    private DynamicCriteriaBuilder() {
    }

    /** {@code key = value} for every entry, joined with AND. */
    public static Criteria buildSingleValueCriteria(R2dbcEntityTemplate template, Class<?> entityClass,
                                                    Map<String, String> filters) {
        RelationalPersistentEntity<?> mapping = mappingOf(template, entityClass);
        return filters.entrySet().stream()
            .map(entry -> {
                RelationalPersistentProperty property = property(mapping, entry.getKey());
                return Criteria.where(property.getName()).is(convert(property, entry.getValue()));
            })
            .reduce(Criteria::and)
            .orElse(Criteria.empty());
    }

    /** {@code key IN (values)} for every entry, joined with AND. */
    public static Criteria buildListValueCriteria(R2dbcEntityTemplate template, Class<?> entityClass,
                                                  Map<String, List<String>> filters) {
        RelationalPersistentEntity<?> mapping = mappingOf(template, entityClass);
        return filters.entrySet().stream()
            .map(entry -> {
                RelationalPersistentProperty property = property(mapping, entry.getKey());
                List<Object> values = entry.getValue().stream().map(value -> convert(property, value)).toList();
                return Criteria.where(property.getName()).in(values);
            })
            .reduce(Criteria::and)
            .orElse(Criteria.empty());
    }

    private static RelationalPersistentEntity<?> mappingOf(R2dbcEntityTemplate template, Class<?> entityClass) {
        return template.getConverter().getMappingContext().getRequiredPersistentEntity(entityClass);
    }

    private static RelationalPersistentProperty property(RelationalPersistentEntity<?> mapping, String name) {
        RelationalPersistentProperty property = mapping.getPersistentProperty(name);
        if (property == null) {
            throw new AppException(ErrorCode.FIELD_INVALID, name);
        }
        return property;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object convert(RelationalPersistentProperty property, String value) {
        Class<?> type = property.getType();
        try {
            if (type == String.class) {
                return value;
            }
            if (type == Integer.class || type == int.class) {
                return Integer.parseInt(value);
            }
            if (type == Long.class || type == long.class) {
                return Long.parseLong(value);
            }
            if (type == Double.class || type == double.class) {
                return Double.parseDouble(value);
            }
            if (type == BigDecimal.class) {
                return new BigDecimal(value);
            }
            if (type == Boolean.class || type == boolean.class) {
                return Boolean.parseBoolean(value);
            }
            if (type == Instant.class) {
                return Instant.parse(value);
            }
            if (type.isEnum()) {
                return Enum.valueOf((Class<? extends Enum>) type, value);
            }
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new AppException(ErrorCode.FIELD_INVALID, property.getName(), e);
        }
        throw new AppException(ErrorCode.FIELD_INVALID, property.getName());
    }
}
