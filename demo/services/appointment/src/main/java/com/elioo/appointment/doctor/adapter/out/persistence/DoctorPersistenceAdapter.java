package com.elioo.appointment.doctor.adapter.out.persistence;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.stereotype.Component;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.adapter.out.persistence.mapper.DoctorEntityMapper;
import com.elioo.appointment.doctor.adapter.out.persistence.repository.DoctorR2dbcRepository;
import com.elioo.appointment.doctor.application.port.out.DoctorPersistencePort;
import com.elioo.appointment.doctor.domain.Doctor;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * R2DBC persistence adapter for Doctor (GUIDE §9). Constraint violations are {@code CONFLICT}, logged by
 * constraint name only (P17); every other failure is {@code DATABASE_ERROR}, logged here once.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DoctorPersistenceAdapter implements DoctorPersistencePort {

    private static final Sort BY_NAME = Sort.by("fullName").ascending().and(Sort.by("id"));

    private final DoctorR2dbcRepository repository;
    private final DoctorEntityMapper mapper;

    @Override
    public Mono<Doctor> create(Doctor doctor) {
        return repository.save(mapper.toEntity(doctor))
                .map(mapper::toDomain)
                .doOnSuccess(saved -> log.debug("Doctor persisted: id={}", saved.getId()))
                .onErrorMap(DataIntegrityViolationException.class, e -> refused(doctor.getId(), e))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Doctor insert failed: id={}", doctor.getId(), e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save doctor", e));
    }

    @Override
    public Mono<Doctor> findLiveByUserId(String userId) {
        return repository.findLiveByUserId(userId)
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("Doctor read by subject: found={}", found != null))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Doctor read failed", e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read doctor", e));
    }

    @Override
    public Mono<Doctor> findLiveById(UUID id) {
        return repository.findLiveById(id)
                .map(mapper::toDomain)
                .doOnSuccess(found -> log.debug("Doctor read: id={}, found={}", id, found != null))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Doctor read failed: id={}", id, e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to read doctor", e));
    }

    @Override
    public Flux<Doctor> findLivePage(String specialty, int page, int size) {
        return repository.selectByCriteria(bySpecialty(specialty), PageRequest.of(page, size, BY_NAME))
                .map(mapper::toDomain)
                .doOnComplete(() -> log.debug("Doctor page read: page={}, size={}", page, size))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Doctor page read failed: page={}", page, e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to list doctors", e));
    }

    @Override
    public Mono<Long> countLive(String specialty) {
        return repository.countByCriteria(bySpecialty(specialty))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Doctor count failed", e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to count doctors", e));
    }

    @Override
    public Mono<Doctor> updateProfile(Doctor doctor) {
        return repository.update(doctor.getId(), Map.of(
                        "fullName", doctor.getFullName(),
                        "specialty", doctor.getSpecialty()))
                .map(mapper::toDomain)
                .doOnSuccess(saved -> log.debug("Doctor updated: id={}", saved.getId()))
                .onErrorMap(this::notFound, e -> new AppException(ErrorCode.DOCTOR_NOT_FOUND))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Doctor update failed: id={}", doctor.getId(), e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to update doctor", e));
    }

    @Override
    public Mono<Void> softDelete(UUID id, Instant deletedAt) {
        return repository.update(id, Map.of("deletedAt", deletedAt))
                .doOnSuccess(saved -> log.debug("Doctor soft-deleted: id={}", id))
                .onErrorMap(this::notFound, e -> new AppException(ErrorCode.DOCTOR_NOT_FOUND))
                .doOnError(e -> !(e instanceof AppException), e -> log.error("Doctor delete failed: id={}", id, e))
                .onErrorMap(e -> !(e instanceof AppException), e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to delete doctor", e))
                .then();
    }

    private static Criteria bySpecialty(String specialty) {
        return specialty == null ? Criteria.empty() : Criteria.where("specialty").is(specialty);
    }

    private boolean notFound(Throwable e) {
        return e instanceof AppException appException && appException.getErrorCode() == ErrorCode.NOT_FOUND;
    }

    private AppException refused(UUID id, DataIntegrityViolationException e) {
        log.warn("Doctor insert refused: constraint={}, id={}", ErrorCodes.constraintName(e), id);
        return new AppException(ErrorCode.CONFLICT);
    }
}
