package com.elioo.reporting.appointment.adapter.out.persistence.repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.elioo.reporting.appointment.adapter.out.persistence.entity.AppointmentViewEntity;
import com.elioo.reporting.appointment.domain.DailyCount;
import com.elioo.reporting.core.messaging.ViewSql;

/**
 * Custom fragment for {@link AppointmentViewJdbcRepository}: the kit's {@link ViewSql} statements on
 * reporting.appointment_view, with the data columns named once, and the daily counts. Instants are
 * bound as UTC {@code OffsetDateTime}s, which the driver writes as {@code timestamptz}.
 *
 * <p>Spring Data finds it by the exact name {@code <RepositoryInterfaceName>Impl}; a missing or
 * misspelt one fails context startup.
 */
@Repository
public class AppointmentViewJdbcRepositoryImpl implements AppointmentViewJdbcRepositoryCustom {

    private static final String TABLE = "reporting.appointment_view";
    /** Every column of the copy but id, source_version and deleted. */
    private static final List<String> DATA_COLUMNS = List.of("doctor_id", "patient_id", "starts_at", "status");
    private static final String UPSERT = ViewSql.upsert(TABLE, DATA_COLUMNS);
    private static final String MARK_DELETED = ViewSql.markDeleted(TABLE, DATA_COLUMNS);
    private static final String REMOVE_TOMBSTONED = ViewSql.removeTombstoned(TABLE);
    /** The UTC day of the start; idx_appointment_view_starts serves the range on live rows. */
    private static final String DAILY_COUNTS = """
            SELECT doctor_id, (starts_at AT TIME ZONE 'UTC')::date AS day, count(*) AS n
            FROM reporting.appointment_view
            WHERE deleted = false
              AND status IN ('REQUESTED','CONFIRMED')
              AND starts_at >= :from AND starts_at < :toExclusive
            GROUP BY 1, 2
            ORDER BY 2, 1
            """;

    private final JdbcClient jdbcClient;

    public AppointmentViewJdbcRepositoryImpl(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public boolean upsert(AppointmentViewEntity row) {
        return jdbcClient.sql(UPSERT)
                .param("id", row.getId())
                .param("doctor_id", row.getDoctorId())
                .param("patient_id", row.getPatientId())
                .param("starts_at", utc(row.getStartsAt()))
                .param("status", row.getStatus())
                .param("source_version", row.getSourceVersion())
                .update() > 0;
    }

    @Override
    public boolean markDeleted(UUID id, long sourceVersion) {
        return jdbcClient.sql(MARK_DELETED)
                .param("id", id)
                .param("source_version", sourceVersion)
                .update() > 0;
    }

    @Override
    public boolean removeTombstoned(UUID id) {
        return jdbcClient.sql(REMOVE_TOMBSTONED)
                .param("id", id)
                .update() > 0;
    }

    @Override
    public List<DailyCount> dailyCounts(Instant from, Instant toExclusive) {
        return jdbcClient.sql(DAILY_COUNTS)
                .param("from", utc(from))
                .param("toExclusive", utc(toExclusive))
                .query((rs, rowNum) -> new DailyCount(rs.getObject("doctor_id", UUID.class),
                        rs.getObject("day", LocalDate.class), rs.getLong("n")))
                .list();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
