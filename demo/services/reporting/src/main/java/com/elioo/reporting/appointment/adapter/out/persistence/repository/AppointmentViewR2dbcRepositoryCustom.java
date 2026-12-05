package com.elioo.reporting.appointment.adapter.out.persistence.repository;

import java.time.Instant;
import java.util.UUID;

import com.elioo.reporting.appointment.adapter.out.persistence.entity.AppointmentViewEntity;
import com.elioo.reporting.appointment.domain.DailyCount;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The copy's writes (spec §5.4), each one statement, conditional on the version, answering whether
 * it changed a row; and the daily counts read from it. Implemented by
 * {@link AppointmentViewR2dbcRepositoryImpl}.
 */
public interface AppointmentViewR2dbcRepositoryCustom {

    /** Inserts the live row, or updates it when {@code row}'s source version is newer. */
    Mono<Boolean> upsert(AppointmentViewEntity row);

    /** Marks the row deleted at {@code sourceVersion} and clears its data; inserts a deleted marker for a new id. */
    Mono<Boolean> markDeleted(UUID id, long sourceVersion);

    /** Deletes the row, only once it is marked deleted. */
    Mono<Boolean> removeTombstoned(UUID id);

    /** The live REQUESTED and CONFIRMED rows starting in [{@code from}, {@code toExclusive}), per doctor per UTC day. */
    Flux<DailyCount> dailyCounts(Instant from, Instant toExclusive);
}
