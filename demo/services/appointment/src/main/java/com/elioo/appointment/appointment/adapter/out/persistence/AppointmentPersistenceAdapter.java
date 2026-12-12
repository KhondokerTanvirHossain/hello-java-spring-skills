package com.elioo.appointment.appointment.adapter.out.persistence;

import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.stereotype.Component;

import com.elioo.appointment.appointment.adapter.out.persistence.mapper.AppointmentEntityMapper;
import com.elioo.appointment.appointment.adapter.out.persistence.repository.AppointmentR2dbcRepository;
import com.elioo.appointment.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * R2DBC persistence adapter for Appointment (GUIDE §9). Maps through MapStruct (D9). A constraint
 * violation is {@code CONFLICT}, logged by constraint name only (P17); a status change that found no
 * row still in the status it read lost a race, and is {@code APPOINTMENT_STATUS_CONFLICT}; every other
 * failure is {@code DATABASE_ERROR}, logged here once with the cause; an {@code AppException} from the base layer
 * passes through, on reads as on the write. Ids only in logs.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AppointmentPersistenceAdapter implements AppointmentPersistencePort {

    private static final Sort LATEST_FIRST = Sort.by("startsAt").descending().and(Sort.by("id"));

    private final AppointmentR2dbcRepository repository;
    private final AppointmentEntityMapper mapper;

    @Override
    public Mono<Appointment> create(Appointment appointment) {
        return repository.save(mapper.toEntity(appointment))
                .map(mapper::toDomain)
                .doOnSuccess(saved -> log.debug("Appointment persisted: id={}", saved.getId()))
                .onErrorMap(DataIntegrityViolationException.class, e -> refused(appointment, e))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment insert failed: id={}, patientId={}", appointment.getId(), appointment.getPatientId(), e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save appointment", e));
    }

    @Override
    public Flux<Appointment> findLiveByPatient(UUID patientId, AppointmentStatus status, int page, int size) {
        return repository.selectOwnedByCriteria(patientId, byStatus(status), page(page, size))
                .map(mapper::toDomain)
                .doOnComplete(() -> log.debug("Appointments read: patientId={}, page={}", patientId, page))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment read failed: patientId={}", patientId, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to list appointments", e));
    }

    @Override
    public Mono<Long> countLiveByPatient(UUID patientId, AppointmentStatus status) {
        return repository.countOwnedByCriteria(patientId, byStatus(status))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment count failed: patientId={}", patientId, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to count appointments", e));
    }

    @Override
    public Mono<Appointment> findLiveByIdAndPatient(UUID id, UUID patientId) {
        return repository.findLiveByIdAndOwner(id, patientId)
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("Appointment read: id={}, found={}", id, found != null))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment read failed: id={}", id, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointment", e));
    }

    @Override
    public Mono<Appointment> findLiveByIdAndPatientForUpdate(UUID id, UUID patientId) {
        return repository.findOwnedForUpdate(id, patientId)
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("Appointment read for update: id={}, found={}", id, found != null))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment read for update failed: id={}", id, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointment", e));
    }

    @Override
    public Flux<Appointment> findLiveByDoctor(UUID doctorId, AppointmentStatus status, int page, int size) {
        return repository.selectForDoctor(doctorId, byStatus(status), page(page, size))
                .map(mapper::toDomain)
                .doOnComplete(() -> log.debug("Appointments read: doctorId={}, page={}", doctorId, page))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment read failed: doctorId={}", doctorId, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to list appointments", e));
    }

    @Override
    public Mono<Long> countLiveByDoctor(UUID doctorId, AppointmentStatus status) {
        return repository.countForDoctor(doctorId, byStatus(status))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment count failed: doctorId={}", doctorId, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to count appointments", e));
    }

    @Override
    public Mono<Appointment> findLiveByIdAndDoctor(UUID id, UUID doctorId) {
        return repository.findLiveByIdAndDoctor(id, doctorId)
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("Appointment read: id={}, found={}", id, found != null))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment read failed: id={}", id, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointment", e));
    }

    @Override
    public Mono<Appointment> findLiveByIdAndDoctorForUpdate(UUID id, UUID doctorId) {
        return repository.findLiveByIdAndDoctorForUpdate(id, doctorId)
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("Appointment read for update: id={}, found={}", id, found != null))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment read for update failed: id={}", id, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointment", e));
    }

    @Override
    public Mono<Appointment> changeStatus(Appointment next, AppointmentStatus expected) {
        return repository.changeStatus(next.getId(), next.getPatientId(), next.getDoctorId(), expected.name(),
                        next.getStatus().name())
                .map(mapper::toDomain)
                .doOnSuccess(saved -> log.debug("Appointment status stored: id={}", saved.getId()))
                .onErrorMap(this::lostTheRace, e -> {
                    log.warn("Appointment changed meanwhile: id={}", next.getId());
                    return new AppException(ErrorCode.APPOINTMENT_STATUS_CONFLICT);
                })
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment status change failed: id={}", next.getId(), e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to change appointment", e));
    }

    @Override
    public Flux<Appointment> findLivePageAfter(UUID afterId, int size) {
        return repository.selectLivePageAfter(afterId, size)
                .map(mapper::toDomain)
                .doOnComplete(() -> log.debug("Appointment page read for republish: afterId={}", afterId))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment page read failed: afterId={}", afterId, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read appointments", e));
    }

    private static Criteria byStatus(AppointmentStatus status) {
        return status == null ? Criteria.empty() : Criteria.where("status").is(status.name());
    }

    private static Pageable page(int page, int size) {
        return PageRequest.of(page, size, LATEST_FIRST);
    }

    /** No live row was still in the status read: another change won, or the row went away. */
    private boolean lostTheRace(Throwable e) {
        return e instanceof AppException appException && appException.getErrorCode() == ErrorCode.NOT_FOUND;
    }

    /** A write the database refused by a constraint (accepted: P17): constraint name and ids only. */
    private AppException refused(Appointment appointment, DataIntegrityViolationException e) {
        log.warn("Appointment insert refused: constraint={}, id={}, patientId={}",
                ErrorCodes.constraintName(e), appointment.getId(), appointment.getPatientId());
        return new AppException(ErrorCode.CONFLICT);
    }
}
