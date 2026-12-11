package com.elioo.analytics.appointmentsperdoctorday.application.port.out;

import java.time.Instant;
import java.util.UUID;

import com.elioo.analytics.appointmentsperdoctorday.domain.AppointmentsPerDoctorDay;
import com.elioo.analytics.appointmentsperdoctorday.domain.ReportRange;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Storage for the appointments-per-doctor-day report (GUIDE §9, P52). Speaks domain types. Every read runs in a
 * transaction; with a scope, the first statement of it sets {@code app.tenant}, so row-level security bounds the rows.
 */
public interface AppointmentsPerDoctorDayPersistencePort {

    /**
     * The report's rows between the range's days, both included.
     *
     * @param tenantScope a tenant's slug, or {@code "*"} for every tenant; null in a service without tenancy
     * @param doctorId    one doctor only; null for all
     */
    Flux<AppointmentsPerDoctorDay> find(String tenantScope, ReportRange range, UUID doctorId);

    /**
     * Applies what raw changed since the last refresh, in one transaction.
     *
     * @param now when the rows it writes were refreshed
     * @return the report rows inserted, changed or deleted; 0 when another refresh holds the lock
     */
    Mono<Integer> refreshIncrementally(Instant now);
}
