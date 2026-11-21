package com.elioo.sample.patient.application.service;

import org.springframework.stereotype.Service;

import com.elioo.sample.patient.application.port.in.PatientUseCase;
import com.elioo.sample.patient.application.port.out.PatientPersistencePort;
import com.elioo.sample.patient.domain.Patient;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Sample fixture. */
@Service
@RequiredArgsConstructor
public class PatientService implements PatientUseCase {

    private final PatientPersistencePort patientPersistencePort;

    @Override
    public Mono<Patient> findByIdentity(String identity) {
        return patientPersistencePort.findLiveByIdentity(identity);
    }
}
