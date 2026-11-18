package {{root}}.core.base;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import org.springframework.data.relational.core.query.Criteria;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

/**
 * Builds read criteria from request filters (GUIDE §9). Every key must be a field the entity
 * declares; anything else fails with {@code FIELD_INVALID}, so a filter name never reaches the
 * query unchecked. Values are bound, typed by the field.
 */
public final class DynamicCriteriaBuilder {

    private DynamicCriteriaBuilder() {
    }

    /** {@code key = value} for every entry, joined with AND. */
    public static Criteria buildSingleValueCriteria(Class<?> entityClass, Map<String, String> filters) {
        return filters.entrySet().stream()
            .map(entry -> Criteria.where(entry.getKey())
                .is(convert(fieldType(entityClass, entry.getKey()), entry.getValue())))
            .reduce(Criteria::and)
            .orElse(Criteria.empty());
    }

    /** {@code key IN (values)} for every entry, joined with AND. */
    public static Criteria buildListValueCriteria(Class<?> entityClass, Map<String, List<String>> filters) {
        return filters.entrySet().stream()
            .map(entry -> {
                Class<?> type = fieldType(entityClass, entry.getKey());
                List<Object> values = entry.getValue().stream().map(value -> convert(type, value)).toList();
                return Criteria.where(entry.getKey()).in(values);
            })
            .reduce(Criteria::and)
            .orElse(Criteria.empty());
    }

    private static Class<?> fieldType(Class<?> entityClass, String fieldName) {
        try {
            Field field = entityClass.getDeclaredField(fieldName);
            return field.getType();
        } catch (NoSuchFieldException e) {
            throw new AppException(ErrorCode.FIELD_INVALID, fieldName, e);
        }
    }

    private static Object convert(Class<?> type, String value) {
        try {
            if (type.equals(Integer.class) || type.equals(int.class)) {
                return Integer.parseInt(value);
            }
            if (type.equals(Long.class) || type.equals(long.class)) {
                return Long.parseLong(value);
            }
            if (type.equals(Double.class) || type.equals(double.class)) {
                return Double.parseDouble(value);
            }
            return value;
        } catch (NumberFormatException e) {
            throw new AppException(ErrorCode.FIELD_INVALID, "filter value is not a number", e);
        }
    }
}
