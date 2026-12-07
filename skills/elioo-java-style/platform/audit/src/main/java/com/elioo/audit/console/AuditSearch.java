package com.elioo.audit.console;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The audit tab's search (GUIDE §17): any of subject, entity, actor and trace, within a time range.
 * Without a {@code from} the last 30 days are searched; without a {@code to} there is no upper bound, so a
 * row from a service whose clock runs ahead is not hidden.
 *
 * @param to   exclusive; null for none
 * @param page from 0, {@link #PAGE_SIZE} rows each
 */
public record AuditSearch(UUID subjectId, String entityType, UUID entityId, String actor, String traceId,
        Instant from, Instant to, int page) {

    public static final int PAGE_SIZE = 50;
    private static final Duration DEFAULT_RANGE = Duration.ofDays(30);

    /**
     * Reads the form's parameters ({@code subjectId, entityType, entityId, actor, traceId, from, to, page}).
     *
     * @throws InvalidSearchException the names of the fields that do not fit; never a value
     */
    public static AuditSearch of(Map<String, String> params, Clock clock) {
        SearchParams read = new SearchParams(params);
        UUID subjectId = read.uuid("subjectId");
        String entityType = read.typeName("entityType");
        UUID entityId = read.uuid("entityId");
        String actor = read.text("actor");
        String traceId = read.text("traceId");
        Instant from = read.instant("from", false);
        Instant to = read.instant("to", true);
        read.range(from, to);
        int page = read.page();
        read.check();
        return new AuditSearch(subjectId, entityType, entityId, actor, traceId,
                from == null ? Instant.now(clock).minus(DEFAULT_RANGE) : from, to, page);
    }

    public AuditSearch withPage(int newPage) {
        return new AuditSearch(subjectId, entityType, entityId, actor, traceId, from, to, newPage);
    }

    /** What the self-audit row and the CSV header record: the filters set, the range searched, and the page when past the first. */
    public Map<String, String> asQuery() {
        Map<String, String> query = new LinkedHashMap<>();
        put(query, "subjectId", subjectId);
        put(query, "entityType", entityType);
        put(query, "entityId", entityId);
        put(query, "actor", actor);
        put(query, "traceId", traceId);
        put(query, "from", from);
        put(query, "to", to);
        if (page > 0) {
            query.put("page", Integer.toString(page));
        }
        return query;
    }

    private static void put(Map<String, String> query, String name, Object value) {
        if (value != null) {
            query.put(name, value.toString());
        }
    }
}
