package com.elioo.audit.console;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The activity tab's search (GUIDE §17): by user, address and trace, within a time range; the range
 * defaults as {@link AuditSearch}'s does.
 *
 * @param userId   the token's subject, as the gateway recorded it
 * @param clientIp an address literal
 * @param to       exclusive; null for none
 * @param page     from 0, {@link #PAGE_SIZE} rows each
 * @param tenant   as {@link AuditSearch#tenant()}: a slug, {@link AuditSearch#NO_TENANT} or null for every row
 */
public record ActivitySearch(String userId, String clientIp, String traceId, Instant from, Instant to, int page,
        String tenant) {

    public static final int PAGE_SIZE = AuditSearch.PAGE_SIZE;
    private static final Duration DEFAULT_RANGE = Duration.ofDays(30);

    /**
     * Reads the form's parameters ({@code userId, clientIp, traceId, from, to, page}).
     *
     * @throws InvalidSearchException the names of the fields that do not fit; never a value
     */
    public static ActivitySearch of(Map<String, String> params, Clock clock) {
        SearchParams read = new SearchParams(params);
        String userId = read.text("userId");
        String clientIp = read.address("clientIp");
        String traceId = read.text("traceId");
        Instant from = read.instant("from", false);
        Instant to = read.instant("to", true);
        read.range(from, to);
        int page = read.page();
        read.check();
        return new ActivitySearch(userId, clientIp, traceId, from == null ? Instant.now(clock).minus(DEFAULT_RANGE) : from,
                to, page, null);
    }

    /** The same search of {@code scoped}'s rows only: a slug, {@link AuditSearch#NO_TENANT}, or null for every row. */
    public ActivitySearch withTenant(String scoped) {
        return new ActivitySearch(userId, clientIp, traceId, from, to, page, scoped);
    }

    /** What the self-audit row records: {@code tab=activity}, the filters set, the range and the page. */
    public Map<String, String> asQuery() {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("tab", "activity");
        put(query, "userId", userId);
        put(query, "clientIp", clientIp);
        put(query, "traceId", traceId);
        put(query, "from", from);
        put(query, "to", to);
        put(query, "tenant", tenant);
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
