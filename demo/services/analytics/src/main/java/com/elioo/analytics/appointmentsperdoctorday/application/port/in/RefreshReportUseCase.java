package com.elioo.analytics.appointmentsperdoctorday.application.port.in;

import reactor.core.publisher.Mono;

/**
 * Brings the appointments-per-doctor-day report up to date from the raw tables (P52, R12). Incremental: it reads only
 * the rows ingested since the last run, and a run that finds another one going changes nothing.
 */
public interface RefreshReportUseCase {

    /**
     * One refresh, in one transaction: all of it or none.
     *
     * @return how many report rows it inserted, changed or deleted; 0 when nothing changed or another refresh holds the lock
     */
    Mono<Integer> refresh();
}
