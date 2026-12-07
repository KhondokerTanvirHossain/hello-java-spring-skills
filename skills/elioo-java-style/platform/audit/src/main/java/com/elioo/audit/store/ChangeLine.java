package com.elioo.audit.store;

import java.util.ArrayList;
import java.util.List;

import tools.jackson.databind.JsonNode;

/**
 * One changed field as the console shows it: its name and its value before and after, as text. A null or
 * absent value reads {@code null}; a value that is not a plain string, number or boolean reads as compact JSON.
 */
public record ChangeLine(String field, String before, String after) {

    /** The lines of a {@code {field: {before, after}}} object, in the order the row holds them; none for anything else. */
    public static List<ChangeLine> of(JsonNode changes) {
        List<ChangeLine> lines = new ArrayList<>();
        if (changes == null || !changes.isObject()) {
            return lines;
        }
        changes.properties().forEach(entry -> {
            JsonNode change = entry.getValue();
            lines.add(new ChangeLine(entry.getKey(), text(change.get("before")), text(change.get("after"))));
        });
        return lines;
    }

    private static String text(JsonNode value) {
        if (value == null || value.isNull()) {
            return "null";
        }
        if (value.isString()) {
            return value.stringValue();
        }
        return value.toString();
    }
}
