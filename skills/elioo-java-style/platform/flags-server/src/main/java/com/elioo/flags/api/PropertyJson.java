package com.elioo.flags.api;

import java.util.List;

import org.ff4j.property.Property;

/**
 * One property in ff4j-webapi 3.0.0's {@code PropertyApiBean} shape, which the clients' refreshers
 * parse (§5.2): the value is always a string, the fixed values are sorted.
 */
public record PropertyJson(String name, String description, String type, String value, List<String> fixedValues) {

    public static PropertyJson of(Property<?> property) {
        List<String> fixed = property.getFixedValues() == null ? List.of()
                : property.getFixedValues().stream().map(String::valueOf).sorted().toList();
        return new PropertyJson(property.getName(), property.getDescription(), property.getType(),
                property.asString(), fixed);
    }
}
