package com.elioo.audit.console;

import java.util.List;

/**
 * A search form with values that do not fit their fields (GUIDE §17). It names the fields and never a value,
 * which can be personal data; the console shows {@link #describe()} to the auditor.
 */
public class InvalidSearchException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final transient List<String> fields;

    public InvalidSearchException(List<String> fields) {
        super("Invalid fields: " + String.join(", ", fields));
        this.fields = List.copyOf(fields);
    }

    public List<String> fields() {
        return fields;
    }

    /** {@code Invalid fields: subjectId, page}. */
    public String describe() {
        return "Invalid fields: " + String.join(", ", fields);
    }
}
