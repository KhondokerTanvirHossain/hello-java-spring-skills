package com.elioo.sample.patient.application.port.out;

import com.elioo.sample.patient.domain.Patient;

import reactor.core.publisher.Mono;

/** Sample fixture. */
public interface PatientPersistencePort {

    Mono<Patient> findLiveByIdentity(String identity);
}
