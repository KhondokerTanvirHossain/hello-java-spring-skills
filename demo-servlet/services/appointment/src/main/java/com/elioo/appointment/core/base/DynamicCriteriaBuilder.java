package com.elioo.appointment.core.base;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.query.Criteria;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Builds read criteria from request filters (GUIDE §9). Every key must be a persistent property
 * of the entity (inherited ones included, transient ones refused); anything else fails with
 * {@code FIELD_INVALID}, so a filter name never reaches the query unchecked. Values are
 * converted to the property's type and bound: text, the number types, {@code true} or
 * {@code false} (any letter case), {@link Instant}, {@link LocalDate}, {@link UUID} and enums. A
 * value the type cannot take, or a property of any other type, is {@code FIELD_INVALID} naming the
 * property: a filter is never read as something the client did not send.
 *
 * <p>Each endpoint passes the keys it allows (accepted: P21); any other key, a mapped one
 * included, is {@code FIELD_INVALID}. The owner column is never on that list: for an owned entity
 * the service adds the owner itself ({@code selectOwnedByCriteria(ownerId, criteria)}), so a
 * client cannot filter by someone else's id.
 */
public final class DynamicCriteriaBuilder {

    private DynamicCriteriaBuilder() {
    }

    /** {@code key = value} for every entry, joined with AND; every key must be in {@code allowed}. */
    public static Criteria buildSingleValueCriteria(JdbcAggregateTemplate template, Class<?> entityClass,
                                                    Map<String, String> filters, Set<String> allowed) {
        onlyAllowed(filters.keySet(), allowed);
        RelationalPersistentEntity<?> mapping = mappingOf(template, entityClass);
        return filters.entrySet().stream()
            .map(entry -> {
                RelationalPersistentProperty property = property(mapping, entry.getKey());
                return Criteria.where(property.getName()).is(convert(property, entry.getValue()));
            })
            .reduce(Criteria::and)
            .orElse(Criteria.empty());
    }

    /** {@code key IN (values)} for every entry, joined with AND; every key must be in {@code allowed}. */
    public static Criteria buildListValueCriteria(JdbcAggregateTemplate template, Class<?> entityClass,
                                                  Map<String, List<String>> filters, Set<String> allowed) {
        onlyAllowed(filters.keySet(), allowed);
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

    private static void onlyAllowed(Set<String> keys, Set<String> allowed) {
        for (String key : keys) {
            if (!allowed.contains(key)) {
                throw new AppException(ErrorCode.FIELD_INVALID, key);
            }
        }
    }

    private static RelationalPersistentEntity<?> mappingOf(JdbcAggregateTemplate template, Class<?> entityClass) {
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
                return parseBoolean(value);
            }
            if (type == Instant.class) {
                return Instant.parse(value);
            }
            if (type == LocalDate.class) {
                return LocalDate.parse(value);
            }
            if (type == UUID.class) {
                return UUID.fromString(value);
            }
            if (type.isEnum()) {
                return Enum.valueOf((Class<? extends Enum>) type, value);
            }
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new AppException(ErrorCode.FIELD_INVALID, property.getName(), e);
        }
        throw new AppException(ErrorCode.FIELD_INVALID, property.getName());
    }

    /** {@code true} or {@code false} only: {@link Boolean#parseBoolean} reads any other text, a typo included, as false. */
    private static boolean parseBoolean(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("not a boolean");
        };
    }
}
