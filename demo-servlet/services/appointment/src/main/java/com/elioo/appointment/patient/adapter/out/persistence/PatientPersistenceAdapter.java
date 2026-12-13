package com.elioo.appointment.patient.adapter.out.persistence;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.patient.adapter.out.persistence.mapper.PatientEntityMapper;
import com.elioo.appointment.patient.adapter.out.persistence.repository.PatientJdbcRepository;
import com.elioo.appointment.patient.application.port.out.PatientPersistencePort;
import com.elioo.appointment.patient.domain.Patient;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Spring Data JDBC persistence adapter for Patient (GUIDE §9). A second profile for the same caller
 * hits the live-row unique index and becomes {@code CONFLICT}, logged by constraint name only (P17);
 * a row gone between the read and the write is {@code PATIENT_NOT_FOUND}; every other failure is
 * {@code DATABASE_ERROR}, logged here once with the cause. Ids only in logs.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PatientPersistenceAdapter implements PatientPersistencePort {

    private final PatientJdbcRepository repository;
    private final PatientEntityMapper mapper;

    @Override
    public Patient create(Patient patient) {
        try {
            Patient saved = mapper.toDomain(repository.save(mapper.toEntity(patient)));
            log.debug("Patient persisted: id={}", saved.getId());
            return saved;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            // Spring Data JDBC wraps a failed statement in DbActionExecutionException: the
            // constraint violation is its cause.
            if (e instanceof DataAccessException dataAccess && dataAccess.contains(DataIntegrityViolationException.class)) {
                throw refused(patient.getId(), dataAccess);
            }
            log.error("Patient insert failed: id={}", patient.getId(), e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to save patient", e);
        }
    }

    @Override
    public Optional<Patient> findLiveByUserId(String userId) {
        try {
            Optional<Patient> found = repository.findLiveByUserId(userId).map(mapper::toDomain);
            log.debug("Patient read by subject: found={}", found.isPresent());
            return found;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Patient read failed", e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read patient", e);
        }
    }

    @Override
    public Patient updateProfile(Patient patient) {
        try {
            Patient saved = mapper.toDomain(repository.update(patient.getId(), Map.of(
                    "fullName", patient.getFullName(),
                    "dateOfBirth", patient.getDateOfBirth())));
            log.debug("Patient updated: id={}", saved.getId());
            return saved;
        } catch (AppException e) {
            throw notFound(e) ? new AppException(ErrorCode.PATIENT_NOT_FOUND) : e;
        } catch (RuntimeException e) {
            log.error("Patient update failed: id={}", patient.getId(), e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to update patient", e);
        }
    }

    @Override
    public void softDelete(UUID id, Instant deletedAt) {
        try {
            repository.update(id, Map.of("deletedAt", deletedAt));
            log.debug("Patient soft-deleted: id={}", id);
        } catch (AppException e) {
            throw notFound(e) ? new AppException(ErrorCode.PATIENT_NOT_FOUND) : e;
        } catch (RuntimeException e) {
            log.error("Patient delete failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to delete patient", e);
        }
    }

    /** The row went away between the read and this write: someone deleted it meanwhile. */
    private static boolean notFound(AppException e) {
        return e.getErrorCode() == ErrorCode.NOT_FOUND;
    }

    /** A write the database refused by a constraint (accepted: P17): constraint name and id only. */
    private AppException refused(UUID id, DataAccessException e) {
        log.warn("Patient insert refused: constraint={}, id={}", ErrorCodes.constraintName(e), id);
        return new AppException(ErrorCode.CONFLICT);
    }
}
