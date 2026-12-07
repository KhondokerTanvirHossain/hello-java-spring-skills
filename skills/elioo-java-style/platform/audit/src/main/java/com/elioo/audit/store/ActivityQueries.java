package com.elioo.audit.store;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import com.elioo.audit.console.ActivitySearch;

/**
 * What the console's activity tab reads from {@code audit.activity_record} (GUIDE §17): a page of a search by
 * user, address, trace and time. Read only; every filter a bound parameter, every search bounded below by
 * {@code from}.
 */
public class ActivityQueries {

    private static final String COLUMNS = """
            id, occurred_at, user_id, method, route, status, duration_ms, trace_id, host(client_ip) AS client_ip,
            app_version, platform, gateway_instance""";

    private final JdbcTemplate jdbc;

    public ActivityQueries(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
    }

    /** One page, newest first: {@link ActivitySearch#PAGE_SIZE} rows from {@code page * PAGE_SIZE}. */
    public List<ActivityRow> search(ActivitySearch search) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM audit.activity_record WHERE occurred_at >= ?");
        args.add(OffsetDateTime.ofInstant(search.from(), ZoneOffset.UTC));
        if (search.to() != null) {
            sql.append(" AND occurred_at < ?");
            args.add(OffsetDateTime.ofInstant(search.to(), ZoneOffset.UTC));
        }
        if (search.userId() != null) {
            sql.append(" AND user_id = ?");
            args.add(search.userId());
        }
        if (search.clientIp() != null) {
            sql.append(" AND client_ip = CAST(? AS inet)");
            args.add(search.clientIp());
        }
        if (search.traceId() != null) {
            sql.append(" AND trace_id = ?");
            args.add(search.traceId());
        }
        sql.append(" ORDER BY occurred_at DESC, id LIMIT ? OFFSET ?");
        args.add(ActivitySearch.PAGE_SIZE);
        args.add((long) search.page() * ActivitySearch.PAGE_SIZE);
        return jdbc.query(sql.toString(), (rs, rowNum) -> row(rs), args.toArray());
    }

    private static ActivityRow row(java.sql.ResultSet rs) throws SQLException {
        return new ActivityRow(rs.getObject("id", UUID.class),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(), rs.getString("user_id"),
                rs.getString("method"), rs.getString("route"), rs.getInt("status"), rs.getInt("duration_ms"),
                rs.getString("trace_id"), rs.getString("client_ip"), rs.getString("app_version"),
                rs.getString("platform"), rs.getString("gateway_instance"));
    }
}
