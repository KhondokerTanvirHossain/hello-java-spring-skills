package com.elioo.audit.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.audit.console.AuditSearch;

import tools.jackson.databind.json.JsonMapper;

/**
 * What the console reads from {@code audit.audit_event} (GUIDE §17): a page of a search, or every row of one
 * for the CSV export. Read only, with the runtime user's SELECT. Every filter is a bound parameter, and every
 * search is bounded below by {@code from}, so the monthly partitions before it are not read.
 *
 * <p>Not transactional on its own: a caller records the console's own row first, outside any transaction
 * ({@link com.elioo.audit.console.ConsoleAuditor}), then calls this.
 */
public class AuditQueries {

    /** Rows fetched per round trip by {@link #stream}: the cursor's window. */
    static final int FETCH_SIZE = 500;
    private static final String COLUMNS = """
            stream, seq, audit_id, service, service_version, entity_type, entity_id, subject_id, action, actor,
            actor_type, actor_roles, occurred_at, trace_id, client_request_id, changes::text AS changes, purpose""";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnly;
    private final JsonMapper mapper;

    public AuditQueries(DataSource dataSource, PlatformTransactionManager transactionManager, JsonMapper mapper) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
        this.jdbc.setFetchSize(FETCH_SIZE);
        this.readOnly = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.readOnly.setReadOnly(true);
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    /** One page, newest first: {@link AuditSearch#PAGE_SIZE} rows from {@code page * PAGE_SIZE}. */
    public List<AuditRow> search(AuditSearch search) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT " + COLUMNS + " FROM audit.audit_event" + where(search, args)
                + " ORDER BY occurred_at DESC, stream, seq DESC LIMIT ? OFFSET ?";
        args.add(AuditSearch.PAGE_SIZE);
        args.add((long) search.page() * AuditSearch.PAGE_SIZE);
        return jdbc.query(sql, (rs, rowNum) -> row(rs), args.toArray());
    }

    /**
     * Every row of the search, oldest first, one at a time through a cursor (fetch size 500) in a read-only
     * transaction: never the whole result in memory. The page number is ignored.
     */
    public void stream(AuditSearch search, Consumer<AuditRow> each) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT " + COLUMNS + " FROM audit.audit_event" + where(search, args)
                + " ORDER BY occurred_at, stream, seq";
        RowCallbackHandler handler = rs -> each.accept(row(rs));
        readOnly.executeWithoutResult(status -> jdbc.query(sql, handler, args.toArray()));
    }

    /**
     * The rows of one tenant's streams that were verified, oldest first, through a cursor in a read-only transaction: of
     * each stream in {@code lastSeq}, the rows up to and including that seq, and no row of any other stream. What a
     * tenant export reads after verifying, so that rows arriving meanwhile are not in the export the verification
     * certifies.
     *
     * @param tenant  the tenant's slug: only its rows, also within those streams
     * @param lastSeq stream to the highest seq to read
     */
    public void streamVerified(String tenant, Map<String, Long> lastSeq, Consumer<AuditRow> each) {
        if (lastSeq.isEmpty()) {
            return;
        }
        String sql = "SELECT " + COLUMNS + " FROM audit.audit_event JOIN unnest(?::text[], ?::bigint[])"
                + " AS cap(cap_stream, cap_seq) ON stream = cap_stream AND seq <= cap_seq"
                + " WHERE occurred_at >= ? AND tenant_id = ? ORDER BY occurred_at, stream, seq";
        String[] streams = lastSeq.keySet().toArray(String[]::new);
        Long[] seqs = Arrays.stream(streams).map(lastSeq::get).toArray(Long[]::new);
        RowCallbackHandler handler = rs -> each.accept(row(rs));
        readOnly.executeWithoutResult(status -> jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql);
            statement.setArray(1, connection.createArrayOf("text", streams));
            statement.setArray(2, connection.createArrayOf("bigint", seqs));
            statement.setObject(3, utc(java.time.Instant.EPOCH));
            statement.setString(4, tenant);
            return statement;
        }, handler));
    }

    private static String where(AuditSearch search, List<Object> args) {
        StringBuilder where = new StringBuilder(" WHERE occurred_at >= ?");
        args.add(utc(search.from()));
        if (search.to() != null) {
            where.append(" AND occurred_at < ?");
            args.add(utc(search.to()));
        }
        if (search.subjectId() != null) {
            where.append(" AND subject_id = ?");
            args.add(search.subjectId());
        }
        if (search.entityType() != null) {
            where.append(" AND entity_type = ?");
            args.add(search.entityType());
        }
        if (search.entityId() != null) {
            where.append(" AND entity_id = ?");
            args.add(search.entityId());
        }
        if (search.actor() != null) {
            where.append(" AND actor = ?");
            args.add(search.actor());
        }
        if (search.traceId() != null) {
            where.append(" AND trace_id = ?");
            args.add(search.traceId());
        }
        if (AuditSearch.NO_TENANT.equals(search.tenant())) {
            where.append(" AND tenant_id IS NULL");
        } else if (search.tenant() != null) {
            where.append(" AND tenant_id = ?");
            args.add(search.tenant());
        }
        return where.toString();
    }

    private AuditRow row(ResultSet rs) throws SQLException {
        String[] roles = (String[]) rs.getArray("actor_roles").getArray();
        return new AuditRow(rs.getString("stream"), rs.getLong("seq"), rs.getObject("audit_id", UUID.class),
                rs.getString("service"), rs.getString("service_version"), rs.getString("entity_type"),
                rs.getObject("entity_id", UUID.class), rs.getObject("subject_id", UUID.class), rs.getString("action"),
                rs.getString("actor"), rs.getString("actor_type"), Arrays.asList(roles),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(), rs.getString("trace_id"),
                rs.getString("client_request_id"), mapper.readTree(rs.getString("changes")), rs.getString("purpose"));
    }

    private static OffsetDateTime utc(java.time.Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
