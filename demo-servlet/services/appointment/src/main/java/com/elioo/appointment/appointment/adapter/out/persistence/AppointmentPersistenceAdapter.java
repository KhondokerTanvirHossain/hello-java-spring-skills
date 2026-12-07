package com.elioo.appointment.appointment.adapter.out.persistence;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.stereotype.Component;

import com.elioo.appointment.appointment.adapter.out.persistence.entity.AppointmentEntity;
import com.elioo.appointment.appointment.adapter.out.persistence.mapper.AppointmentEntityMapper;
import com.elioo.appointment.appointment.adapter.out.persistence.repository.AppointmentJdbcRepository;
import com.elioo.appointment.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Spring Data JDBC persistence adapter for Appointment (GUIDE §9). Maps through MapStruct (D9). A
 * constraint violation is {@code CONFLICT}, logged by constraint name only (P17); a status change
 * that found no row still in the status it read lost a race, and is
 * {@code APPOINTMENT_STATUS_CONFLICT}; every other failure is {@code DATABASE_ERROR}, logged here once
 * with the cause; an {@code AppException} from the base layer passes through. Ids only in logs.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AppointmentPersistenceAdapter implements AppointmentPersistencePort {

    /** Latest start first; the id breaks ties so pages never overlap. */
    private static final Sort LATEST_FIRST = Sort.by("startsAt").descending().and(Sort.by("id"));

    private final AppointmentJdbcRepository repository;
    private final AppointmentEntityMapper mapper;

    @Override
    public Appointment create(Appointment appointment) {
        try {
            Appointment saved = mapper.toDomain(repository.save(mapper.toEntity(appointment)));
            log.debug("Appointment persisted: id={}", saved.getId());
            return saved;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            // Spring Data JDBC wraps a failed statement in DbActionExecutionException: the
            // constraint violation is its cause.
            if (e instanceof DataAccessException dataAccess && dataAccess.contains(DataIntegrityViolationException.class)) {
                throw refused(appointment, dataAccess);
            }
            log.error("Appointment insert failed: id={}, patientId={}", appointment.getId(), appointment.getPatientId(), e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to save appointment", e);
        }
    }

    @Override
    public Page<Appointment> findLiveByPatient(UUID patientId, AppointmentStatus status, Pageable pageable) {
        Criteria criteria = byStatus(status);
        Pageable latestFirst = latestFirst(pageable);
        try {
            Page<Appointment> page = page(() -> repository.selectOwnedByCriteria(patientId, criteria, latestFirst),
                    latestFirst, () -> repository.countOwnedByCriteria(patientId, criteria));
            log.debug("Appointments read: patientId={}, page={}", patientId, pageable.getPageNumber());
            return page;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment read failed: patientId={}", patientId, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to list appointments", e);
        }
    }

    @Override
    public Optional<Appointment> findLiveByIdAndPatient(UUID id, UUID patientId) {
        try {
            Optional<Appointment> found = repository.findLiveByIdAndOwner(id, patientId).map(mapper::toDomain);
            log.debug("Appointment read: id={}, found={}", id, found.isPresent());
            return found;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment read failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointment", e);
        }
    }

    @Override
    public Optional<Appointment> findLiveByIdAndPatientForUpdate(UUID id, UUID patientId) {
        try {
            Optional<Appointment> found = repository.findOwnedForUpdate(id, patientId).map(mapper::toDomain);
            log.debug("Appointment read for update: id={}, found={}", id, found.isPresent());
            return found;
        } catch (AppException | IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment read for update failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointment", e);
        }
    }

    @Override
    public Page<Appointment> findLiveByDoctor(UUID doctorId, AppointmentStatus status, Pageable pageable) {
        Criteria criteria = byStatus(status);
        Pageable latestFirst = latestFirst(pageable);
        try {
            Page<Appointment> page = page(() -> repository.selectForDoctor(doctorId, criteria, latestFirst),
                    latestFirst, () -> repository.countForDoctor(doctorId, criteria));
            log.debug("Appointments read: doctorId={}, page={}", doctorId, pageable.getPageNumber());
            return page;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment read failed: doctorId={}", doctorId, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to list appointments", e);
        }
    }

    @Override
    public Optional<Appointment> findLiveByIdAndDoctor(UUID id, UUID doctorId) {
        try {
            Optional<Appointment> found = repository.findLiveByIdAndDoctor(id, doctorId).map(mapper::toDomain);
            log.debug("Appointment read: id={}, found={}", id, found.isPresent());
            return found;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment read failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointment", e);
        }
    }

    @Override
    public Optional<Appointment> findLiveByIdAndDoctorForUpdate(UUID id, UUID doctorId) {
        try {
            Optional<Appointment> found = repository.findLiveByIdAndDoctorForUpdate(id, doctorId).map(mapper::toDomain);
            log.debug("Appointment read for update: id={}, found={}", id, found.isPresent());
            return found;
        } catch (AppException | IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment read for update failed: id={}", id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointment", e);
        }
    }

    @Override
    public Appointment changeStatus(Appointment next, AppointmentStatus expected) {
        try {
            Appointment saved = mapper.toDomain(repository.changeStatus(next.getId(), next.getPatientId(),
                    next.getDoctorId(), expected.name(), next.getStatus().name()));
            log.debug("Appointment status stored: id={}", saved.getId());
            return saved;
        } catch (AppException e) {
            if (e.getErrorCode() == ErrorCode.NOT_FOUND) {
                // No live row was still in the status read: another change won, or the row went away.
                log.warn("Appointment changed meanwhile: id={}", next.getId());
                throw new AppException(ErrorCode.APPOINTMENT_STATUS_CONFLICT);
            }
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment status change failed: id={}", next.getId(), e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to change appointment", e);
        }
    }

    @Override
    public List<Appointment> findLivePageAfter(UUID afterId, int size) {
        try {
            List<Appointment> page = repository.selectLivePageAfter(afterId, size).stream().map(mapper::toDomain).toList();
            log.debug("Appointment page read for republish: afterId={}", afterId);
            return page;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment page read failed: afterId={}", afterId, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointments", e);
        }
    }

    private Page<Appointment> page(Supplier<List<AppointmentEntity>> rows, Pageable pageable, LongSupplier total) {
        List<Appointment> content = rows.get().stream().map(mapper::toDomain).toList();
        return PageableExecutionUtils.getPage(content, pageable, total);
    }

    private static Criteria byStatus(AppointmentStatus status) {
        return status == null ? Criteria.empty() : Criteria.where("status").is(status.name());
    }

    private static Pageable latestFirst(Pageable pageable) {
        return PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), LATEST_FIRST);
    }

    /** A write the database refused by a constraint (accepted: P17): constraint name and ids only. */
    private AppException refused(Appointment appointment, DataAccessException e) {
        log.warn("Appointment insert refused: constraint={}, id={}, patientId={}",
                ErrorCodes.constraintName(e), appointment.getId(), appointment.getPatientId());
        return new AppException(ErrorCode.CONFLICT);
    }
}
