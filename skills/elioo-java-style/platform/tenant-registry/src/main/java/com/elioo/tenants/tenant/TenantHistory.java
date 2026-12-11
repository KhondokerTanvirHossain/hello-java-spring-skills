package com.elioo.tenants.tenant;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.simple.JdbcClient;

import com.elioo.tenants.core.util.Ids;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The registry's own trail (R13): what was done to each tenant, by whom and when. Append-only: the runtime user can
 * insert and read the table and nothing more (changeset grant-runtime-user.sql).
 */
public class TenantHistory {

    private static final TypeReference<Map<String, Object>> DETAIL = new TypeReference<>() { };
    /** A key that would hold a credential. The history never holds one (GLOBALS: secrets). */
    private static final Pattern SECRET_KEY = Pattern.compile("password|secret|token", Pattern.CASE_INSENSITIVE);

    private final JdbcClient jdbc;
    private final JsonMapper mapper;
    private final Clock clock;

    public TenantHistory(JdbcClient jdbc, JsonMapper mapper, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** One row of a tenant's trail. */
    public record HistoryRow(UUID id, Instant at, String actor, String action, Map<String, Object> detail) {
    }

    /**
     * Appends a row, in the caller's transaction when there is one.
     *
     * @param action the verb, such as {@code created} or {@code step.done}
     * @param detail the facts; null is none
     * @throws IllegalArgumentException a detail key names a password, secret or token (the value is never echoed)
     */
    public void record(String tenantId, String actor, String action, Map<String, Object> detail) {
        if (detail != null) {
            detail.keySet().forEach(key -> {
                if (SECRET_KEY.matcher(key.toLowerCase(Locale.ROOT)).find()) {
                    throw new IllegalArgumentException("a history detail never holds a password, a secret or a token");
                }
            });
        }
        jdbc.sql("INSERT INTO registry.tenant_history (id, tenant_id, at, actor, action, detail)"
                        + " VALUES (:id, :tenant, :at, :actor, :action, CAST(:detail AS jsonb))")
                .param("id", Ids.newId())
                .param("tenant", tenantId)
                .param("at", Timestamp.from(clock.instant()))
                .param("actor", actor)
                .param("action", action)
                .param("detail", detail == null ? null : mapper.writeValueAsString(detail), java.sql.Types.VARCHAR)
                .update();
    }

    /** A tenant's trail, oldest first. */
    public List<HistoryRow> of(String tenantId) {
        return jdbc.sql("SELECT id, at, actor, action, detail::text AS detail FROM registry.tenant_history"
                        + " WHERE tenant_id = :tenant ORDER BY at, id")
                .param("tenant", tenantId)
                .query((rs, row) -> new HistoryRow(rs.getObject("id", UUID.class), rs.getTimestamp("at").toInstant(),
                        rs.getString("actor"), rs.getString("action"), readDetail(rs.getString("detail"))))
                .list();
    }

    /** Whether the tenant's latest attempt to send its hosts to the identity provider failed. */
    public boolean lastSyncFailed(String tenantId) {
        return jdbc.sql("SELECT action FROM registry.tenant_history WHERE tenant_id = :tenant"
                        + " AND action IN ('hosts-synced', 'hosts-sync-failed') ORDER BY at DESC, id DESC LIMIT 1")
                .param("tenant", tenantId).query(String.class).optional().map("hosts-sync-failed"::equals).orElse(false);
    }

    private Map<String, Object> readDetail(String json) {
        return json == null ? Map.of() : new LinkedHashMap<>(mapper.readValue(json, DETAIL));
    }
}
