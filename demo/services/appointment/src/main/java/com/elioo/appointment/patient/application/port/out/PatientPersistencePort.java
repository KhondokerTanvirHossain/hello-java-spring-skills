package com.elioo.appointment.patient.application.port.out;

import java.time.Instant;
import java.util.UUID;

import com.elioo.appointment.patient.domain.Patient;

import reactor.core.publisher.Mono;

/**
 * Storage for patient profiles (GUIDE §9), in domain types. A profile is found by its token
 * subject only, so a caller never reaches someone else's.
 */
public interface PatientPersistencePort {

    Mono<Patient> create(Patient patient);

    /** The live profile of this token subject; empty when none. */
    Mono<Patient> findLiveByUserId(String userId);

    /** Stores the name and date of birth of a profile read by {@link #findLiveByUserId}. */
    Mono<Patient> updateProfile(Patient patient);

    Mono<Void> softDelete(UUID id, Instant deletedAt);
}
