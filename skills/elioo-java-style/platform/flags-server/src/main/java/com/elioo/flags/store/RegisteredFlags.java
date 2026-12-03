package com.elioo.flags.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** What each service registered, on {@code flags.flag_registration}: one row per route flag or switch. */
@Component
public class RegisteredFlags {

    public enum Kind { ROUTE, SWITCH }

    public record RegisteredFlag(String uid, Kind kind, String service, Boolean released,
            Instant firstRegisteredAt, Instant lastRegisteredAt) {
    }

    private final JdbcClient jdbc;

    public RegisteredFlags(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Upserts the row; {@code first_registered_at} is kept, the rest follows the latest registration. */
    public void touch(String uid, Kind kind, String service, Boolean released, Instant now) {
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        jdbc.sql("""
                INSERT INTO flags.flag_registration (uid, kind, service, released, first_registered_at, last_registered_at)
                VALUES (:uid, :kind, :service, :released, :at, :at)
                ON CONFLICT (uid) DO UPDATE SET kind = EXCLUDED.kind, service = EXCLUDED.service,
                    released = EXCLUDED.released,
                    last_registered_at = GREATEST(flags.flag_registration.first_registered_at, EXCLUDED.last_registered_at)
                """)
                .param("uid", uid)
                .param("kind", kind.name())
                .param("service", service)
                .param("released", released, java.sql.Types.BOOLEAN)
                .param("at", at)
                .update();
    }

    /** The route flags of the service that its last registration marked unreleased. */
    public Set<String> unreleasedRoutes(String service) {
        return new LinkedHashSet<>(jdbc.sql("""
                SELECT uid FROM flags.flag_registration
                WHERE service = :service AND kind = 'ROUTE' AND released = false ORDER BY uid
                """)
                .param("service", service)
                .query(String.class)
                .list());
    }

    public List<RegisteredFlag> all() {
        return jdbc.sql("""
                SELECT uid, kind, service, released, first_registered_at, last_registered_at
                FROM flags.flag_registration ORDER BY uid
                """)
                .query(RegisteredFlags::map)
                .list();
    }

    private static RegisteredFlag map(ResultSet rs, int row) throws SQLException {
        return new RegisteredFlag(rs.getString("uid"), Kind.valueOf(rs.getString("kind")), rs.getString("service"),
                (Boolean) rs.getObject("released"),
                rs.getObject("first_registered_at", OffsetDateTime.class).toInstant(),
                rs.getObject("last_registered_at", OffsetDateTime.class).toInstant());
    }
}
