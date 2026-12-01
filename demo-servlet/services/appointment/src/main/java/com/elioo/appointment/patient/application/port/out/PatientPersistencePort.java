package com.elioo.appointment.patient.application.port.out;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.elioo.appointment.patient.domain.Patient;

/**
 * Storage for patient profiles (GUIDE §9), in domain types. A profile is found by its token
 * subject only, so a caller never reaches someone else's.
 */
public interface PatientPersistencePort {

    Patient create(Patient patient);

    /** The live profile of this token subject; empty when none. */
    Optional<Patient> findLiveByUserId(String userId);

    /** Stores the name and date of birth of a profile read by {@link #findLiveByUserId}. */
    Patient updateProfile(Patient patient);

    void softDelete(UUID id, Instant deletedAt);
}
