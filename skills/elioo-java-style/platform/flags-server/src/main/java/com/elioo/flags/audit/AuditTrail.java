package com.elioo.flags.audit;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.elioo.flags.core.filters.MDCKeys;
import com.elioo.flags.core.util.Ids;

import tools.jackson.databind.json.JsonMapper;

/**
 * The audit trail on {@code flags.audit_event} (§5.7). It only inserts and reads: the runtime user
 * has no other right on the table. {@link #record} joins the caller's transaction, so a change and
 * its row commit or roll back together.
 */
@Component
public class AuditTrail {

    private static final String COLUMNS =
            "id, at, actor, actor_type, action, target_type, target, before::text AS before, after::text AS after, trace_id";

    private final JdbcClient jdbc;
    private final Clock clock;
    private final JsonMapper jsonMapper;

    public AuditTrail(JdbcClient jdbc, Clock clock, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.jsonMapper = jsonMapper;
    }

    /** Writes one row; {@code before} and {@code after} are serialised to JSON, null stays NULL. */
    public void record(Actor actor, String action, TargetType targetType, String target, Object before, Object after) {
        jdbc.sql("""
                INSERT INTO flags.audit_event (id, at, actor, actor_type, action, target_type, target, before, after, trace_id)
                VALUES (:id, :at, :actor, :actorType, :action, :targetType, :target, CAST(:before AS jsonb), CAST(:after AS jsonb), :traceId)
                """)
                .param("id", Ids.newId())
                .param("at", OffsetDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC))
                .param("actor", actor.name())
                .param("actorType", actor.type().name())
                .param("action", action)
                .param("targetType", targetType.name())
                .param("target", target)
                .param("before", json(before), java.sql.Types.VARCHAR)
                .param("after", json(after), java.sql.Types.VARCHAR)
                .param("traceId", MDC.get(MDCKeys.TRACE_ID), java.sql.Types.VARCHAR)
                .update();
    }

    /** Newest first, {@link AuditQuery#PAGE_SIZE} rows per page. */
    public List<AuditEvent> find(AuditQuery query) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM flags.audit_event WHERE true");
        List<Object[]> params = new ArrayList<>();
        if (!isBlank(query.target())) {
            sql.append(" AND target LIKE :target ESCAPE '\\'");
            params.add(new Object[] {"target", "%" + escapeLike(query.target()) + "%"});
        }
        if (!isBlank(query.actor())) {
            sql.append(" AND actor = :actor");
            params.add(new Object[] {"actor", query.actor()});
        }
        LocalDate from = query.from();
        if (from != null) {
            sql.append(" AND at >= :from");
            params.add(new Object[] {"from", from.atStartOfDay().atOffset(ZoneOffset.UTC)});
        }
        LocalDate to = query.to();
        if (to != null) {
            sql.append(" AND at < :to");
            params.add(new Object[] {"to", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC)});
        }
        sql.append(" ORDER BY at DESC, id DESC LIMIT :limit OFFSET :offset");
        JdbcClient.StatementSpec statement = jdbc.sql(sql.toString())
                .param("limit", AuditQuery.PAGE_SIZE)
                .param("offset", (long) Math.max(query.page(), 0) * AuditQuery.PAGE_SIZE);
        for (Object[] param : params) {
            statement = statement.param((String) param[0], param[1]);
        }
        return statement.query(AuditTrail::map).list();
    }

    /** True when a person (a USER row) acted on the feature after its latest CREATE row. */
    public boolean changedByUserSinceCreated(String featureUid) {
        Optional<UUID> created = latestCreate(featureUid).map(CreateRow::id);
        // The row order is (at, id): ids are UUIDv7, so they break a tie within one instant.
        String sql = """
                SELECT EXISTS (
                    SELECT 1 FROM flags.audit_event u
                    WHERE u.target_type = 'FEATURE' AND u.target = :uid AND u.actor_type = 'USER'
                      AND (CAST(:createdId AS uuid) IS NULL OR (u.at, u.id) > (
                            SELECT c.at, c.id FROM flags.audit_event c WHERE c.id = CAST(:createdId AS uuid))))
                """;
        return Boolean.TRUE.equals(jdbc.sql(sql)
                .param("uid", featureUid)
                .param("createdId", created.map(UUID::toString).orElse(null), java.sql.Types.VARCHAR)
                .query(Boolean.class)
                .single());
    }

    /** True when the feature's latest CREATE row is a registration's and made it off ({@code after.enable = false}). */
    public boolean createdOffByRegistration(String featureUid) {
        return latestCreate(featureUid)
                .map(row -> row.actorType() == ActorType.REGISTRATION && "false".equals(row.enable()))
                .orElse(false);
    }

    private Optional<CreateRow> latestCreate(String featureUid) {
        return jdbc.sql("""
                SELECT id, actor_type, after ->> 'enable' AS enable FROM flags.audit_event
                WHERE target_type = 'FEATURE' AND target = :uid AND action = 'CREATE'
                ORDER BY at DESC, id DESC LIMIT 1
                """)
                .param("uid", featureUid)
                .query((rs, row) -> new CreateRow(rs.getObject("id", UUID.class),
                        ActorType.valueOf(rs.getString("actor_type")), rs.getString("enable")))
                .optional();
    }

    private record CreateRow(UUID id, ActorType actorType, String enable) {
    }

    private String json(Object value) {
        return value == null ? null : jsonMapper.writeValueAsString(value);
    }

    /** Makes {@code %}, {@code _} and the escape character itself match literally in a LIKE. */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static AuditEvent map(ResultSet rs, int row) throws SQLException {
        return new AuditEvent(rs.getObject("id", UUID.class),
                rs.getObject("at", OffsetDateTime.class).toInstant(),
                rs.getString("actor"),
                ActorType.valueOf(rs.getString("actor_type")),
                rs.getString("action"),
                TargetType.valueOf(rs.getString("target_type")),
                rs.getString("target"),
                rs.getString("before"),
                rs.getString("after"),
                rs.getString("trace_id"));
    }
}
