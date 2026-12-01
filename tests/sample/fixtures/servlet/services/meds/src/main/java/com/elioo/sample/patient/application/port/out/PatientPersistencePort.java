package com.elioo.sample.patient.application.port.out;

import java.util.Optional;

import com.elioo.sample.patient.domain.Patient;

/** Sample fixture. */
public interface PatientPersistencePort {

    Optional<Patient> findLiveByIdentity(String identity);
}
