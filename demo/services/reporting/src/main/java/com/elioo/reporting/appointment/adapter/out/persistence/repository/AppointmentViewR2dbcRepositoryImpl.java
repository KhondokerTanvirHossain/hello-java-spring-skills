package com.elioo.reporting.appointment.adapter.out.persistence.repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;

import com.elioo.reporting.appointment.adapter.out.persistence.entity.AppointmentViewEntity;
import com.elioo.reporting.appointment.domain.DailyCount;
import com.elioo.reporting.core.messaging.ViewSql;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Custom fragment for {@link AppointmentViewR2dbcRepository}: the kit's {@link ViewSql} statements on
 * reporting.appointment_view, with the data columns named once, and the daily counts.
 *
 * <p>Spring Data finds it by the exact name {@code <RepositoryInterfaceName>Impl}; a missing or
 * misspelt one fails context startup.
 */
@Repository
public class AppointmentViewR2dbcRepositoryImpl implements AppointmentViewR2dbcRepositoryCustom {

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

    private final DatabaseClient databaseClient;

    public AppointmentViewR2dbcRepositoryImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Mono<Boolean> upsert(AppointmentViewEntity row) {
        return databaseClient.sql(UPSERT)
                .bind("id", row.getId())
                .bind("doctor_id", row.getDoctorId())
                .bind("patient_id", row.getPatientId())
                .bind("starts_at", row.getStartsAt())
                .bind("status", row.getStatus())
                .bind("source_version", row.getSourceVersion())
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Boolean> markDeleted(UUID id, long sourceVersion) {
        return databaseClient.sql(MARK_DELETED)
                .bind("id", id)
                .bind("source_version", sourceVersion)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Boolean> removeTombstoned(UUID id) {
        return databaseClient.sql(REMOVE_TOMBSTONED)
                .bind("id", id)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Flux<DailyCount> dailyCounts(Instant from, Instant toExclusive) {
        return databaseClient.sql(DAILY_COUNTS)
                .bind("from", from)
                .bind("toExclusive", toExclusive)
                .map(row -> new DailyCount(row.get("doctor_id", UUID.class), row.get("day", LocalDate.class),
                        row.get("n", Long.class)))
                .all();
    }
}
