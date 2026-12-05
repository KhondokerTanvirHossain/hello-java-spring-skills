package com.elioo.reporting.appointment.application.port.in;

import java.util.UUID;

import com.elioo.reporting.appointment.application.port.in.dto.request.ApplyAppointmentChangeRequestDto;

import reactor.core.publisher.Mono;

/**
 * Keeps this service's copy of the Appointments it reads (GUIDE §16, accepted: P50). Called by the
 * listener, one event at a time; an event at the copy's version or older changes nothing, so a
 * duplicate, a late older event or a replay is harmless.
 */
public interface ApplyAppointmentChangeUseCase {

    /** {@code DELETED} marks the copy deleted and clears its data; any other change upserts it. */
    Mono<Void> apply(ApplyAppointmentChangeRequestDto change);

    /** The tombstone: removes the copy once it is marked deleted; a live copy stays. */
    Mono<Void> removeTombstoned(UUID id);
}
