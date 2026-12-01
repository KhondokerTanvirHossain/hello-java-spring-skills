package com.elioo.sample.patient.application.service;

import org.springframework.stereotype.Service;

import com.elioo.sample.core.util.exception.AppException;
import com.elioo.sample.core.validation.ErrorCode;
import com.elioo.sample.patient.application.port.in.PatientUseCase;
import com.elioo.sample.patient.application.port.in.dto.response.PatientRefDto;
import com.elioo.sample.patient.application.port.out.PatientPersistencePort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Sample fixture: an identity with no live patient is a rejected request, decided (and logged WARN) here. */
@Service
@RequiredArgsConstructor
@Slf4j
public class PatientService implements PatientUseCase {

    private final PatientPersistencePort patientPersistencePort;

    @Override
    public PatientRefDto findByIdentity(String identity) {
        return patientPersistencePort.findLiveByIdentity(identity)
                .map(patient -> new PatientRefDto(patient.id()))
                .orElseThrow(() -> {
                    log.warn("Patient not found for the caller: userId={}", identity);
                    return new AppException(ErrorCode.PATIENT_NOT_FOUND);
                });
    }
}
