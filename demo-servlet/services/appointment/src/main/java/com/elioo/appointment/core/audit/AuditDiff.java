package com.elioo.appointment.core.audit;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What an audit event records of an entity's change, read from its audit view records: every
 * component except {@link AuditSecret} ones, and only those whose JSON differs. Error messages
 * name the record class, never a value.
 */
public final class AuditDiff {

    private AuditDiff() {
    }

    /**
     * @param before the state before, or null on create
     * @param after  the state after, or null on delete
     * @return the changed fields in component order; on create or delete every non-secret field
     */
    public static Map<String, FieldChange> changes(Record before, Record after, JsonMapper mapper) {
        if (before == null && after == null) {
            throw new IllegalArgumentException("An audit change needs a before or an after");
        }
        if (before != null && after != null && before.getClass() != after.getClass()) {
            throw new IllegalArgumentException("before and after are different record types: "
                    + before.getClass().getName() + " and " + after.getClass().getName());
        }
        Class<?> type = before != null ? before.getClass() : after.getClass();
        Map<String, FieldChange> changes = new LinkedHashMap<>();
        for (RecordComponent component : type.getRecordComponents()) {
            if (component.isAnnotationPresent(AuditSecret.class)) {
                continue;
            }
            JsonNode old = json(before, component, mapper);
            JsonNode now = json(after, component, mapper);
            if (before == null || after == null || !old.equals(now)) {
                changes.put(component.getName(), new FieldChange(old, now));
            }
        }
        return changes;
    }

    /** The value of the one {@link AuditSubject} component, or null when the record has none. */
    public static UUID subjectOf(Record view) {
        RecordComponent subject = null;
        for (RecordComponent component : view.getClass().getRecordComponents()) {
            if (!component.isAnnotationPresent(AuditSubject.class)) {
                continue;
            }
            if (subject != null) {
                throw new IllegalArgumentException(view.getClass().getName() + " has more than one @AuditSubject");
            }
            if (component.getType() != UUID.class) {
                throw new IllegalArgumentException(view.getClass().getName()
                        + " has @AuditSubject on a component that is not a UUID");
            }
            subject = component;
        }
        return subject == null ? null : (UUID) read(view, subject);
    }

    private static JsonNode json(Record state, RecordComponent component, JsonMapper mapper) {
        return state == null ? mapper.nullNode() : mapper.valueToTree(read(state, component));
    }

    private static Object read(Record state, RecordComponent component) {
        try {
            var accessor = component.getAccessor();
            accessor.setAccessible(true);
            return accessor.invoke(state);
        } catch (IllegalAccessException | InvocationTargetException e) {
            throw new IllegalStateException("Cannot read " + state.getClass().getName() + "." + component.getName(), e);
        }
    }
}
