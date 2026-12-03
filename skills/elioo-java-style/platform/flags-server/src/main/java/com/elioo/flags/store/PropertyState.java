package com.elioo.flags.store;

import java.util.List;

import org.ff4j.property.Property;

/** A property as the audit trail records it: name, type, value as text, and its allowed values. */
public record PropertyState(String name, String type, String value, List<String> fixedValues) {

    public static PropertyState of(Property<?> property) {
        List<String> fixed = property.getFixedValues() == null ? List.of()
                : property.getFixedValues().stream().map(String::valueOf).sorted().toList();
        return new PropertyState(property.getName(), property.getType(), property.asString(), fixed);
    }
}
