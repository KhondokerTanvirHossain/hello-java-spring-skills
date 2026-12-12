package com.elioo.appointment.patient.adapter.out.persistence;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.patient.adapter.out.persistence.mapper.PatientEntityMapper;
import com.elioo.appointment.patient.adapter.out.persistence.repository.PatientR2dbcRepository;
import com.elioo.appointment.patient.application.port.out.PatientPersistencePort;
import com.elioo.appointment.patient.domain.Patient;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * R2DBC persistence adapter for Patient (GUIDE §9). A second profile for the same caller hits the
 * live-row unique index and becomes {@code CONFLICT}, logged by constraint name only (P17); every
 * other failure is {@code DATABASE_ERROR}, logged here once with the cause. Ids only in logs.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PatientPersistenceAdapter implements PatientPersistencePort {

    private final PatientR2dbcRepository repository;
    private final PatientEntityMapper mapper;

    @Override
    public Mono<Patient> create(Patient patient) {
        return repository.save(mapper.toEntity(patient))
                .map(mapper::toDomain)
                .doOnSuccess(saved -> log.debug("Patient persisted: id={}", saved.getId()))
                .onErrorMap(DataIntegrityViolationException.class, e -> refused(patient.getId(), e))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Patient insert failed: id={}", patient.getId(), e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save patient", e));
    }

    @Override
    public Mono<Patient> findLiveByUserId(String userId) {
        return repository.findLiveByUserId(userId)
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("Patient read by subject: found={}", found != null))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Patient read failed", e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read patient", e));
    }

    @Override
    public Mono<Patient> updateProfile(Patient patient) {
        return repository.update(patient.getId(), Map.of(
                        "fullName", patient.getFullName(),
                        "dateOfBirth", patient.getDateOfBirth()))
                .map(mapper::toDomain)
                .doOnSuccess(saved -> log.debug("Patient updated: id={}", saved.getId()))
                .onErrorMap(this::notFound, e -> new AppException(ErrorCode.PATIENT_NOT_FOUND))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Patient update failed: id={}", patient.getId(), e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to update patient", e));
    }

    @Override
    public Mono<Void> softDelete(UUID id, Instant deletedAt) {
        return repository.update(id, Map.of("deletedAt", deletedAt))
                .doOnSuccess(saved -> log.debug("Patient soft-deleted: id={}", id))
                .onErrorMap(this::notFound, e -> new AppException(ErrorCode.PATIENT_NOT_FOUND))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Patient delete failed: id={}", id, e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to delete patient", e))
                .then();
    }

    /** The row went away between the read and this write: someone deleted it meanwhile. */
    private boolean notFound(Throwable e) {
        return e instanceof AppException appException && appException.getErrorCode() == ErrorCode.NOT_FOUND;
    }

    /** A write the database refused by a constraint (accepted: P17): constraint name and id only. */
    private AppException refused(UUID id, DataIntegrityViolationException e) {
        log.warn("Patient insert refused: constraint={}, id={}", ErrorCodes.constraintName(e), id);
        return new AppException(ErrorCode.CONFLICT);
    }
}
