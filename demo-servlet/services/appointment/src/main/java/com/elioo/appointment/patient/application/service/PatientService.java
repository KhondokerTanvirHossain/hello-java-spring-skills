package com.elioo.appointment.patient.application.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.patient.application.mapper.PatientResponseMapper;
import com.elioo.appointment.patient.application.port.in.PatientUseCase;
import com.elioo.appointment.patient.application.port.in.dto.request.PatientProfileRequestDto;
import com.elioo.appointment.patient.application.port.in.dto.response.PatientRefDto;
import com.elioo.appointment.patient.application.port.in.dto.response.PatientResponseDto;
import com.elioo.appointment.patient.application.port.out.PatientPersistencePort;
import com.elioo.appointment.patient.domain.Patient;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Implements {@link PatientUseCase}: the caller's own profile, by the token's subject. The rules are
 * the domain's ({@code Patient}); today's date comes from the injected {@link Clock} (decided: D2).
 *
 * <p>Logs follow GUIDE §7: ids and error codes only; the name and date of birth never appear. The
 * caller's {@code userId} is already on every line.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PatientService implements PatientUseCase {

    private final PatientPersistencePort patientPersistencePort;
    private final PatientResponseMapper responseMapper;
    private final Clock clock;

    @Override
    @Transactional
    public PatientResponseDto register(Caller caller, PatientProfileRequestDto request) {
        log.debug("Registering patient");
        try {
            Patient candidate;
            try {
                candidate = Patient.register(caller.userId(), request.fullName(), request.dateOfBirth(), today());
            } catch (AppException e) {
                log.warn("Patient registration rejected: code={}", e.getErrorCode());
                throw e;
            }
            PatientResponseDto saved = responseMapper.toDto(patientPersistencePort.create(candidate));
            log.info("Patient registered: id={}", saved.id());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Registering patient failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public PatientResponseDto getOwn(Caller caller) {
        log.debug("Reading own patient profile");
        try {
            return responseMapper.toDto(own(caller));
        } catch (RuntimeException e) {
            log.debug("Reading own patient profile failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    @Transactional
    public PatientResponseDto updateOwn(Caller caller, PatientProfileRequestDto request) {
        log.debug("Updating own patient profile");
        try {
            Patient patient = own(caller);
            Patient changed;
            try {
                changed = patient.withProfile(request.fullName(), request.dateOfBirth(), today());
            } catch (AppException e) {
                log.warn("Patient profile update rejected: id={}, code={}", patient.getId(), e.getErrorCode());
                throw e;
            }
            PatientResponseDto saved = responseMapper.toDto(patientPersistencePort.updateProfile(changed));
            log.info("Patient profile updated: id={}", saved.id());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Updating own patient profile failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    @Transactional
    public void deleteOwn(Caller caller) {
        log.debug("Deleting own patient profile");
        try {
            Patient patient = own(caller);
            patientPersistencePort.softDelete(patient.getId(), Instant.now(clock));
            log.info("Patient profile deleted: id={}", patient.getId());
        } catch (RuntimeException e) {
            log.debug("Deleting own patient profile failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public PatientRefDto findByIdentity(String userId) {
        return new PatientRefDto(patientPersistencePort.findLiveByUserId(userId)
                .orElseThrow(() -> {
                    log.warn("Patient profile not found for the caller");
                    return new AppException(ErrorCode.PATIENT_NOT_FOUND);
                })
                .getId());
    }

    private Patient own(Caller caller) {
        return patientPersistencePort.findLiveByUserId(caller.userId())
                .orElseThrow(() -> {
                    log.warn("Patient profile not found for the caller");
                    return new AppException(ErrorCode.PATIENT_NOT_FOUND);
                });
    }

    private LocalDate today() {
        return LocalDate.now(clock);
    }
}
