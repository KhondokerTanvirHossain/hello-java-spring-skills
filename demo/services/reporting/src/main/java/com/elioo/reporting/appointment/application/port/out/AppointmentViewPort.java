package com.elioo.reporting.appointment.application.port.out;

import java.time.Instant;
import java.util.UUID;

import com.elioo.reporting.appointment.domain.AppointmentView;
import com.elioo.reporting.appointment.domain.DailyCount;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Storage for the Appointment copy (GUIDE §9, §16). Every write is conditional on the version: the
 * answer is false when the event was older than the row, or repeated, and nothing changed.
 */
public interface AppointmentViewPort {

    /** Inserts the copy, or updates it when {@code view}'s version is newer; false: ignored. */
    Mono<Boolean> upsert(AppointmentView view);

    /** Marks the copy deleted at {@code version} and clears its data, or leaves a deleted marker for an id never seen. */
    Mono<Boolean> markDeleted(UUID id, long version);

    /** Removes the copy only when it is marked deleted. */
    Mono<Boolean> removeTombstoned(UUID id);

    /**
     * The live copies with status REQUESTED or CONFIRMED starting in [{@code from}, {@code toExclusive}),
     * counted per doctor per UTC day of the start, ordered by day, then doctor id.
     */
    Flux<DailyCount> dailyCounts(Instant from, Instant toExclusive);
}
