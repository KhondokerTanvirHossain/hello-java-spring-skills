package com.elioo.appointment.core.audit;

import java.util.regex.Pattern;

/**
 * What was done to the entity: {@code CREATED}, {@code UPDATED}, {@code DELETED}, {@code VIEWED}
 * or a domain word such as {@code RESCHEDULED}.
 *
 * @param name one upper-case word, {@code [A-Z][A-Z_]{0,39}}
 */
public record AuditAction(String name) {

    private static final Pattern WORD = Pattern.compile("[A-Z][A-Z_]{0,39}");

    public static final AuditAction CREATED = new AuditAction("CREATED");
    public static final AuditAction UPDATED = new AuditAction("UPDATED");
    public static final AuditAction DELETED = new AuditAction("DELETED");
    public static final AuditAction VIEWED = new AuditAction("VIEWED");

    public AuditAction {
        if (name == null || !WORD.matcher(name).matches()) {
            throw new IllegalArgumentException("An audit action is one upper-case word, [A-Z][A-Z_]{0,39}");
        }
    }

    public static AuditAction of(String domainWord) {
        return new AuditAction(domainWord);
    }
}
