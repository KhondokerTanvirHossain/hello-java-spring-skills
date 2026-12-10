package com.elioo.audit.store;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.audit.console.ActivitySearch;
import com.elioo.audit.console.AuditSearch;

/**
 * What the console's activity tab reads from {@code audit.activity_record} (GUIDE §17): a page of a search by
 * user, address, trace and time. Read only; every filter a bound parameter, every search bounded below by
 * {@code from}.
 */
public class ActivityQueries {

    private static final String COLUMNS = """
            id, occurred_at, user_id, method, route, status, duration_ms, trace_id, host(client_ip) AS client_ip,
            app_version, platform, gateway_instance""";

    /** Rows fetched per round trip by {@link #stream}: the cursor's window. */
    static final int FETCH_SIZE = 500;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnly;

    public ActivityQueries(DataSource dataSource, PlatformTransactionManager transactionManager) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
        this.jdbc.setFetchSize(FETCH_SIZE);
        this.readOnly = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.readOnly.setReadOnly(true);
    }

    /** One page, newest first: {@link ActivitySearch#PAGE_SIZE} rows from {@code page * PAGE_SIZE}. */
    public List<ActivityRow> search(ActivitySearch search) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT " + COLUMNS + " FROM audit.activity_record" + where(search, args)
                + " ORDER BY occurred_at DESC, id LIMIT ? OFFSET ?";
        args.add(ActivitySearch.PAGE_SIZE);
        args.add((long) search.page() * ActivitySearch.PAGE_SIZE);
        return jdbc.query(sql, (rs, rowNum) -> row(rs), args.toArray());
    }

    /**
     * Every row of the search, oldest first, one at a time through a cursor in a read-only transaction: never the whole
     * result in memory (the tenant export). The page number is ignored.
     */
    public void stream(ActivitySearch search, Consumer<ActivityRow> each) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT " + COLUMNS + " FROM audit.activity_record" + where(search, args)
                + " ORDER BY occurred_at, id";
        RowCallbackHandler handler = rs -> each.accept(row(rs));
        readOnly.executeWithoutResult(status -> jdbc.query(sql, handler, args.toArray()));
    }

    private static String where(ActivitySearch search, List<Object> args) {
        StringBuilder where = new StringBuilder(" WHERE occurred_at >= ?");
        args.add(OffsetDateTime.ofInstant(search.from(), ZoneOffset.UTC));
        if (search.to() != null) {
            where.append(" AND occurred_at < ?");
            args.add(OffsetDateTime.ofInstant(search.to(), ZoneOffset.UTC));
        }
        if (search.userId() != null) {
            where.append(" AND user_id = ?");
            args.add(search.userId());
        }
        if (search.clientIp() != null) {
            where.append(" AND client_ip = CAST(? AS inet)");
            args.add(search.clientIp());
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

    private static ActivityRow row(java.sql.ResultSet rs) throws SQLException {
        return new ActivityRow(rs.getObject("id", UUID.class),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(), rs.getString("user_id"),
                rs.getString("method"), rs.getString("route"), rs.getInt("status"), rs.getInt("duration_ms"),
                rs.getString("trace_id"), rs.getString("client_ip"), rs.getString("app_version"),
                rs.getString("platform"), rs.getString("gateway_instance"));
    }
}
