package com.elioo.appointment.doctor.adapter.out.persistence;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.stereotype.Component;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.adapter.out.persistence.mapper.DoctorEntityMapper;
import com.elioo.appointment.doctor.adapter.out.persistence.repository.DoctorJdbcRepository;
import com.elioo.appointment.doctor.application.port.out.DoctorPersistencePort;
import com.elioo.appointment.doctor.domain.Doctor;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Spring Data JDBC persistence adapter for Doctor (GUIDE §9). Constraint violations are
 * {@code CONFLICT}, logged by constraint name only (P17); a row gone between the read and the write
 * is {@code DOCTOR_NOT_FOUND}; every other failure is {@code DATABASE_ERROR}, logged here once. An
 * {@code AppException} from the base layer passes through as it is.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DoctorPersistenceAdapter implements DoctorPersistencePort {

    /** The directory's order: by name, the id breaking ties so pages never overlap. */
    private static final Sort BY_NAME = Sort.by("fullName").ascending().and(Sort.by("id"));

    private final DoctorJdbcRepository repository;
    private final DoctorEntityMapper mapper;

    @Override
    public Doctor create(Doctor doctor) {
        try {
            Doctor saved = mapper.toDomain(repository.save(mapper.toEntity(doctor)));
            log.debug("Doctor persisted: id={}", saved.getId());
            return saved;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            // Spring Data JDBC wraps a failed statement in DbActionExecutionException: the
            // constraint violation is its cause.
            if (e instanceof DataAccessException dataAccess && dataAccess.contains(DataIntegrityViolationException.class)) {
                throw refused(doctor.getId(), dataAccess);
            }
            log.error("Doctor insert failed: id={}", doctor.getId(), e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to save doctor", e);
        }
    }

    @Override
    public Optional<Doctor> findLiveByUserId(String userId) {
        try {
            Optional<Doctor> found = repository.findLiveByUserId(userId).map(mapper::toDomain);
            log.debug("Doctor read by subject: found={}", found.isPresent());
            return found;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Doctor read failed", e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read doctor", e);
        }
    }

    @Override
    public Optional<Doctor> findLiveById(UUID id) {
        try {
            Optional<Doctor> found = repository.findLiveById(id).map(mapper::toDomain);
            log.debug("Doctor read: id={}, found={}", id, found.isPresent());
            return found;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Doctor read failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read doctor", e);
        }
    }

    @Override
    public Page<Doctor> findLivePage(String specialty, Pageable pageable) {
        Criteria criteria = specialty == null ? Criteria.empty() : Criteria.where("specialty").is(specialty);
        Pageable byName = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), BY_NAME);
        try {
            List<Doctor> rows = repository.selectByCriteria(criteria, byName).stream().map(mapper::toDomain).toList();
            Page<Doctor> page = PageableExecutionUtils.getPage(rows, byName, () -> repository.countByCriteria(criteria));
            log.debug("Doctor page read: page={}, count={}", pageable.getPageNumber(), rows.size());
            return page;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Doctor page read failed: page={}", pageable.getPageNumber(), e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to list doctors", e);
        }
    }

    @Override
    public Doctor updateProfile(Doctor doctor) {
        try {
            Doctor saved = mapper.toDomain(repository.update(doctor.getId(), Map.of(
                    "fullName", doctor.getFullName(),
                    "specialty", doctor.getSpecialty())));
            log.debug("Doctor updated: id={}", saved.getId());
            return saved;
        } catch (AppException e) {
            throw notFound(e) ? new AppException(ErrorCode.DOCTOR_NOT_FOUND) : e;
        } catch (RuntimeException e) {
            log.error("Doctor update failed: id={}", doctor.getId(), e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to update doctor", e);
        }
    }

    @Override
    public void softDelete(UUID id, Instant deletedAt) {
        try {
            repository.update(id, Map.of("deletedAt", deletedAt));
            log.debug("Doctor soft-deleted: id={}", id);
        } catch (AppException e) {
            throw notFound(e) ? new AppException(ErrorCode.DOCTOR_NOT_FOUND) : e;
        } catch (RuntimeException e) {
            log.error("Doctor delete failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to delete doctor", e);
        }
    }

    /** The row went away between the read and this write: someone deleted it meanwhile. */
    private static boolean notFound(AppException e) {
        return e.getErrorCode() == ErrorCode.NOT_FOUND;
    }

    private AppException refused(UUID id, DataAccessException e) {
        log.warn("Doctor insert refused: constraint={}, id={}", ErrorCodes.constraintName(e), id);
        return new AppException(ErrorCode.CONFLICT);
    }
}
