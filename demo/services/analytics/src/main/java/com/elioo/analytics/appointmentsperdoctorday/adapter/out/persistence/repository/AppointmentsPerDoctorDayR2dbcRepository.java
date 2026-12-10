package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import com.elioo.analytics.appointmentsperdoctorday.domain.AppointmentsPerDoctorDay;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The report's SQL (P52). Not a Spring Data repository: the report has no entity, only two statements' worth of
 * reads and one refresh, so {@link AppointmentsPerDoctorDayR2dbcRepositoryImpl} speaks SQL through the
 * {@code DatabaseClient}. Every method expects to run inside the adapter's transaction. No logging here.
 */
public interface AppointmentsPerDoctorDayR2dbcRepository {

    /**
     * The rows between two days, ordered by day, then doctor. With a scope, {@code app.tenant} is set first, inside
     * the caller's transaction, and the rows carry their tenant; with none, the single-tenant table is read.
     */
    Flux<AppointmentsPerDoctorDay> find(String tenantScope, LocalDate from, LocalDate to, UUID doctorId);

    /** One incremental refresh; the report rows inserted, changed or deleted. 0 when another refresh holds the lock. */
    Mono<Integer> refreshIncrementally(Instant now);
}
