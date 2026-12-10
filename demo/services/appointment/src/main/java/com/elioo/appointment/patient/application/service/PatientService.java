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
import reactor.core.publisher.Mono;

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
    public Mono<PatientResponseDto> register(Caller caller, PatientProfileRequestDto request) {
        log.debug("Registering patient");
        return Mono.defer(() -> {
                    Patient candidate;
                    try {
                        candidate = Patient.register(caller.userId(), request.fullName(), request.dateOfBirth(), today());
                    } catch (AppException e) {
                        log.warn("Patient registration rejected: code={}", e.getErrorCode());
                        return Mono.<Patient>error(e);
                    }
                    return patientPersistencePort.create(candidate);
                })
                .map(responseMapper::toDto)
                .doOnSuccess(saved -> log.info("Patient registered: id={}", saved.id()))
                .doOnError(e -> log.debug("Registering patient failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<PatientResponseDto> getOwn(Caller caller) {
        log.debug("Reading own patient profile");
        return own(caller)
                .map(responseMapper::toDto)
                .doOnError(e -> log.debug("Reading own patient profile failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional
    public Mono<PatientResponseDto> updateOwn(Caller caller, PatientProfileRequestDto request) {
        log.debug("Updating own patient profile");
        return own(caller)
                .flatMap(patient -> {
                    Patient changed;
                    try {
                        changed = patient.withProfile(request.fullName(), request.dateOfBirth(), today());
                    } catch (AppException e) {
                        log.warn("Patient profile update rejected: id={}, code={}", patient.getId(), e.getErrorCode());
                        return Mono.<Patient>error(e);
                    }
                    return patientPersistencePort.updateProfile(changed);
                })
                .map(responseMapper::toDto)
                .doOnSuccess(saved -> log.info("Patient profile updated: id={}", saved.id()))
                .doOnError(e -> log.debug("Updating own patient profile failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional
    public Mono<Void> deleteOwn(Caller caller) {
        log.debug("Deleting own patient profile");
        return own(caller)
                .flatMap(patient -> patientPersistencePort.softDelete(patient.getId(), Instant.now(clock))
                        .doOnSuccess(done -> log.info("Patient profile deleted: id={}", patient.getId())))
                .doOnError(e -> log.debug("Deleting own patient profile failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<PatientRefDto> findByIdentity(String userId) {
        return patientPersistencePort.findLiveByUserId(userId)
                .map(patient -> new PatientRefDto(patient.getId()));
    }

    private Mono<Patient> own(Caller caller) {
        return patientPersistencePort.findLiveByUserId(caller.userId())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Patient profile not found for the caller");
                    return Mono.error(new AppException(ErrorCode.PATIENT_NOT_FOUND));
                }));
    }

    private LocalDate today() {
        return LocalDate.now(clock);
    }
}
