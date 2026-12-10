package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.analytics.appointmentsperdoctorday.domain.AppointmentsPerDoctorDay;

/**
 * SQL for the appointments-per-doctor-day report (P52, R12), on {@code report.*} and
 * {@code raw.appointment_appointment}.
 *
 * <p>The refresh is the steps of R12, in one transaction at read committed. It does not need one snapshot of raw:
 * the advisory lock comes before any read of raw (with tenancy only the {@code app.tenant} setting precedes it), so
 * the one run that holds it is the only writer of the source and report tables, and the rows it works on are read
 * once, into a temporary table, after the lock. (At repeatable read the snapshot would be taken before the lock, and
 * a second replica could fail with a serialization error.)
 * <ol>
 *   <li>try the advisory lock; without it, answer 0;</li>
 *   <li>read the raw rows ingested after the watermark minus two minutes, into a temporary table that counts or does
 *       not count each (live, not hard-deleted, with a doctor and a start time, status not CANCELLED or DECLINED; a
 *       row missing either counts nowhere, so it cannot fail the run);</li>
 *   <li>the affected (doctor, day) pairs: where those rows were counted before, and where they count now;</li>
 *   <li>upsert the counted rows into the source table, delete the others;</li>
 *   <li>recount the affected pairs from the source table: upsert the changed counts, delete the pairs with none;</li>
 *   <li>move the watermark to the newest ingestion time read, or keep it.</li>
 * </ol>
 * The days are UTC dates. The temporary tables vanish at commit or rollback. The transaction has a timeout
 * ({@code elioo.analytics.refresh-timeout-seconds}, default 120): Spring hands the remaining time to every statement
 * as its query timeout, so a statement that hangs fails the run instead of parking its thread.
 *
 * <p>With tenancy ({@code elioo.tenancy.enabled}) every table but the watermark carries {@code tenant_id}: the changed
 * rows, the pairs, the source rows and the report are keyed by tenant first, so two tenants' rows never merge, and the
 * refresh runs with {@code app.tenant = '*'}, the all-tenants marker the row-level security lets through (R11: kit code
 * sets it only for the admin route and this job). The statements are the same in both modes except for the tenant
 * column and its join term.
 */
@Repository
public class AppointmentsPerDoctorDayJdbcRepositoryImpl implements AppointmentsPerDoctorDayJdbcRepository {

    /** The all-tenants marker (R11): the refresh reads and writes every tenant's rows. */
    private static final String ALL_TENANTS = "*";
    private static final String REPORT = "appointments-per-doctor-day";
    private static final String RAW = "raw.appointment_appointment";
    private static final String TABLE = "report.appointments_per_doctor_day";
    private static final String SRC = "report.appointments_per_doctor_day_src";
    private static final String STATE = "report.refresh_state";

    private static final String SET_TENANT = "SELECT set_config('app.tenant', ?, true)";

    private static final String TRY_LOCK =
            "SELECT pg_try_advisory_xact_lock(hashtext('report.appointments_per_doctor_day')) AS locked";

    private final JdbcClient jdbcClient;
    private final boolean tenancy;
    private final String changed;
    private final String affected;
    private final String upsertSrc;
    private final String deleteSrc;
    private final String upsertTable;
    private final String deleteEmptyPairs;
    private final String moveWatermark;

    public AppointmentsPerDoctorDayJdbcRepositoryImpl(JdbcClient jdbcClient,
                                                      @Value("${elioo.tenancy.enabled:false}") boolean tenancy) {
        this.jdbcClient = jdbcClient;
        this.tenancy = tenancy;
        // The tenant's part of each statement: a column in a list, and a term of a join; empty without tenancy.
        String col = tenancy ? "tenant_id, " : "";
        String sCol = tenancy ? "s.tenant_id, " : "";
        String aCol = tenancy ? "a.tenant_id, " : "";
        String cOnS = tenancy ? "c.tenant_id = s.tenant_id AND " : "";
        String sOnA = tenancy ? "s.tenant_id = a.tenant_id AND " : "";
        String rOnA = tenancy ? "r.tenant_id = a.tenant_id AND " : "";
        this.changed = """
                CREATE TEMPORARY TABLE apdd_changed ON COMMIT DROP AS
                SELECT %1$sid, doctor_id, (starts_at AT TIME ZONE 'UTC')::date AS day,
                       coalesce(deleted_at IS NULL AND NOT __deleted AND doctor_id IS NOT NULL AND starts_at IS NOT NULL
                                AND status NOT IN ('CANCELLED', 'DECLINED'), false) AS counts,
                       __ingested_at
                FROM %2$s
                WHERE __ingested_at > coalesce((SELECT watermark FROM %3$s WHERE report = CAST(:report AS text)),
                                               '-infinity'::timestamptz) - interval '2 minutes'
                """.formatted(col, RAW, STATE);
        this.affected = """
                CREATE TEMPORARY TABLE apdd_affected ON COMMIT DROP AS
                SELECT %1$ss.doctor_id, s.day FROM %2$s s JOIN apdd_changed c ON %3$sc.id = s.id
                UNION
                SELECT %4$sdoctor_id, day FROM apdd_changed WHERE counts
                """.formatted(sCol, SRC, cOnS, col);
        this.upsertSrc = """
                INSERT INTO %1$s (%2$sid, doctor_id, day)
                SELECT %2$sid, doctor_id, day FROM apdd_changed WHERE counts
                ON CONFLICT (%2$sid) DO UPDATE SET doctor_id = EXCLUDED.doctor_id, day = EXCLUDED.day
                """.formatted(SRC, col);
        this.deleteSrc = "DELETE FROM %s s USING apdd_changed c WHERE %sc.id = s.id AND NOT c.counts"
                .formatted(SRC, cOnS);
        this.upsertTable = """
                INSERT INTO %1$s AS r (%2$sday, doctor_id, appointments, refreshed_at)
                SELECT %3$sa.day, a.doctor_id, count(*), CAST(:now AS timestamptz)
                FROM apdd_affected a JOIN %4$s s ON %5$ss.doctor_id = a.doctor_id AND s.day = a.day
                GROUP BY %3$sa.day, a.doctor_id
                ON CONFLICT (%2$sday, doctor_id) DO UPDATE
                SET appointments = EXCLUDED.appointments, refreshed_at = EXCLUDED.refreshed_at
                WHERE r.appointments <> EXCLUDED.appointments
                """.formatted(TABLE, col, aCol, SRC, sOnA);
        this.deleteEmptyPairs = """
                DELETE FROM %1$s r USING apdd_affected a
                WHERE %2$sr.day = a.day AND r.doctor_id = a.doctor_id
                  AND NOT EXISTS (SELECT 1 FROM %3$s s WHERE %4$ss.doctor_id = a.doctor_id AND s.day = a.day)
                """.formatted(TABLE, rOnA, SRC, sOnA);
        this.moveWatermark = """
                INSERT INTO %s (report, watermark)
                SELECT CAST(:report AS text), max(__ingested_at) FROM apdd_changed HAVING count(*) > 0
                ON CONFLICT (report) DO UPDATE SET watermark = greatest(refresh_state.watermark, EXCLUDED.watermark)
                """.formatted(STATE);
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
        if (tenancy) {
            jdbcClient.sql(SET_TENANT).param(ALL_TENANTS).query(String.class).optional();
        }
        Boolean locked = jdbcClient.sql(TRY_LOCK).query(Boolean.class).single();
        if (!Boolean.TRUE.equals(locked)) {
            return 0;
        }
        run(changed, "report", REPORT);
        run(affected);
        run(upsertSrc);
        run(deleteSrc);
        int upserted = run(upsertTable, "now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        int deleted = run(deleteEmptyPairs);
        run(moveWatermark, "report", REPORT);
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
