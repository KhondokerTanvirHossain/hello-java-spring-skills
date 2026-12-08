package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import {{root}}.{{feature}}.domain.AppointmentsPerDoctorDay;

/**
 * SQL for the appointments-per-doctor-day report (P52, R12), on {@code report.*} and
 * {@code raw.{{source_context}}_appointment}.
 *
 * <p>The refresh is the steps of R12, in one transaction at read committed. It does not need one snapshot of raw:
 * the advisory lock is the first statement, so the one run that holds it is the only writer of the source and report
 * tables, and the rows it works on are read once, into a temporary table, after the lock. (At repeatable read the
 * snapshot would be taken before the lock, and a second replica could fail with a serialization error.)
 * <ol>
 *   <li>try the advisory lock; without it, answer 0;</li>
 *   <li>read the raw rows ingested after the watermark minus two minutes, into a temporary table that counts or does
 *       not count each (live, not hard-deleted, status not CANCELLED or DECLINED);</li>
 *   <li>the affected (doctor, day) pairs: where those rows were counted before, and where they count now;</li>
 *   <li>upsert the counted rows into the source table, delete the others;</li>
 *   <li>recount the affected pairs from the source table: upsert the changed counts, delete the pairs with none;</li>
 *   <li>move the watermark to the newest ingestion time read, or keep it.</li>
 * </ol>
 * The days are UTC dates. The temporary tables vanish at commit or rollback. The transaction has a timeout
 * ({@code elioo.analytics.refresh-timeout-seconds}, default 120): Spring hands the remaining time to every statement
 * as its query timeout, so a statement that hangs fails the run instead of parking its thread.
 */
@Repository
public class AppointmentsPerDoctorDayJdbcRepositoryImpl implements AppointmentsPerDoctorDayJdbcRepository {

    private static final String REPORT = "appointments-per-doctor-day";
    private static final String RAW = "raw.{{source_context}}_appointment";
    private static final String TABLE = "report.appointments_per_doctor_day";
    private static final String SRC = "report.appointments_per_doctor_day_src";
    private static final String STATE = "report.refresh_state";

    private static final String SET_TENANT = "SELECT set_config('app.tenant', ?, true)";

    private static final String TRY_LOCK =
            "SELECT pg_try_advisory_xact_lock(hashtext('report.appointments_per_doctor_day')) AS locked";

    private static final String CHANGED = """
            CREATE TEMPORARY TABLE apdd_changed ON COMMIT DROP AS
            SELECT id, doctor_id, (starts_at AT TIME ZONE 'UTC')::date AS day,
                   coalesce(deleted_at IS NULL AND NOT __deleted AND status NOT IN ('CANCELLED', 'DECLINED'), false) AS counts,
                   __ingested_at
            FROM %s
            WHERE __ingested_at > coalesce((SELECT watermark FROM %s WHERE report = CAST(:report AS text)),
                                           '-infinity'::timestamptz) - interval '2 minutes'
            """.formatted(RAW, STATE);

    private static final String AFFECTED = """
            CREATE TEMPORARY TABLE apdd_affected ON COMMIT DROP AS
            SELECT s.doctor_id, s.day FROM %s s JOIN apdd_changed c ON c.id = s.id
            UNION
            SELECT doctor_id, day FROM apdd_changed WHERE counts
            """.formatted(SRC);

    private static final String UPSERT_SRC = """
            INSERT INTO %s (id, doctor_id, day)
            SELECT id, doctor_id, day FROM apdd_changed WHERE counts
            ON CONFLICT (id) DO UPDATE SET doctor_id = EXCLUDED.doctor_id, day = EXCLUDED.day
            """.formatted(SRC);

    private static final String DELETE_SRC =
            "DELETE FROM %s s USING apdd_changed c WHERE s.id = c.id AND NOT c.counts".formatted(SRC);

    private static final String UPSERT_TABLE = """
            INSERT INTO %s AS r (day, doctor_id, appointments, refreshed_at)
            SELECT a.day, a.doctor_id, count(*), CAST(:now AS timestamptz)
            FROM apdd_affected a JOIN %s s ON s.doctor_id = a.doctor_id AND s.day = a.day
            GROUP BY a.day, a.doctor_id
            ON CONFLICT (day, doctor_id) DO UPDATE
            SET appointments = EXCLUDED.appointments, refreshed_at = EXCLUDED.refreshed_at
            WHERE r.appointments <> EXCLUDED.appointments
            """.formatted(TABLE, SRC);

    private static final String DELETE_EMPTY_PAIRS = """
            DELETE FROM %s r USING apdd_affected a
            WHERE r.day = a.day AND r.doctor_id = a.doctor_id
              AND NOT EXISTS (SELECT 1 FROM %s s WHERE s.doctor_id = a.doctor_id AND s.day = a.day)
            """.formatted(TABLE, SRC);

    private static final String MOVE_WATERMARK = """
            INSERT INTO %s (report, watermark)
            SELECT CAST(:report AS text), max(__ingested_at) FROM apdd_changed HAVING count(*) > 0
            ON CONFLICT (report) DO UPDATE SET watermark = greatest(refresh_state.watermark, EXCLUDED.watermark)
            """.formatted(STATE);

    private final JdbcClient jdbcClient;

    public AppointmentsPerDoctorDayJdbcRepositoryImpl(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AppointmentsPerDoctorDay> find(String tenantScope, LocalDate from, LocalDate to, UUID doctorId) {
        boolean scoped = tenantScope != null;
        if (scoped) {
            jdbcClient.sql(SET_TENANT).param(tenantScope).query(String.class).optional();
        }
        String sql = "SELECT " + (scoped ? "tenant_id, " : "") + "day, doctor_id, appointments FROM " + TABLE
                + " WHERE day BETWEEN :from AND :to" + (doctorId == null ? "" : " AND doctor_id = :doctorId")
                + " ORDER BY day, doctor_id" + (scoped ? ", tenant_id" : "");
        JdbcClient.StatementSpec query = jdbcClient.sql(sql).param("from", from).param("to", to);
        if (doctorId != null) {
            query = query.param("doctorId", doctorId);
        }
        return query.query((rs, rowNum) -> row(rs, scoped)).list();
    }

    private static AppointmentsPerDoctorDay row(ResultSet rs, boolean scoped) throws SQLException {
        return new AppointmentsPerDoctorDay(
                scoped ? rs.getString("tenant_id") : null,
                rs.getObject("day", LocalDate.class),
                rs.getObject("doctor_id", UUID.class),
                rs.getInt("appointments"));
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED,
            timeoutString = "${elioo.analytics.refresh-timeout-seconds:120}")
    public int refreshIncrementally(Instant now) {
        Boolean locked = jdbcClient.sql(TRY_LOCK).query(Boolean.class).single();
        if (!Boolean.TRUE.equals(locked)) {
            return 0;
        }
        run(CHANGED, "report", REPORT);
        run(AFFECTED);
        run(UPSERT_SRC);
        run(DELETE_SRC);
        int upserted = run(UPSERT_TABLE, "now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        int deleted = run(DELETE_EMPTY_PAIRS);
        run(MOVE_WATERMARK, "report", REPORT);
        return upserted + deleted;
    }

    /** One statement, answering the rows it touched. */
    private int run(String sql) {
        return jdbcClient.sql(sql).update();
    }

    private int run(String sql, String name, Object value) {
        return jdbcClient.sql(sql).param(name, value).update();
    }
}
