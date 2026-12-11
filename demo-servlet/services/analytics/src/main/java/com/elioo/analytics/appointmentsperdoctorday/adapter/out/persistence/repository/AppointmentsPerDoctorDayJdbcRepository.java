package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.elioo.analytics.appointmentsperdoctorday.domain.AppointmentsPerDoctorDay;

/**
 * The report's SQL (P52). Not a Spring Data repository: the report has no entity, only a read and one refresh, so
 * {@link AppointmentsPerDoctorDayJdbcRepositoryImpl} speaks SQL through the {@code JdbcClient}. Each method opens
 * its own transaction. No logging here.
 */
public interface AppointmentsPerDoctorDayJdbcRepository {

    /**
     * The rows between two days, ordered by day, then doctor. With a scope, {@code app.tenant} is set first, inside
     * the transaction, and the rows carry their tenant; with none, the single-tenant table is read.
     */
    List<AppointmentsPerDoctorDay> find(String tenantScope, LocalDate from, LocalDate to, UUID doctorId);

    /** One incremental refresh; the report rows inserted, changed or deleted. 0 when another refresh holds the lock. */
    int refreshIncrementally(Instant now);
}
