package com.elioo.appointment.doctor.application.service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.application.mapper.DoctorResponseMapper;
import com.elioo.appointment.doctor.application.port.in.DoctorUseCase;
import com.elioo.appointment.doctor.application.port.in.dto.request.DoctorProfileRequestDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorPageDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorRefDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorResponseDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;
import com.elioo.appointment.doctor.application.port.out.DoctorPersistencePort;
import com.elioo.appointment.doctor.domain.Doctor;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Implements {@link DoctorUseCase}. The rules are the domain's ({@code Doctor}); logs carry ids and
 * error codes only (GUIDE §7).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DoctorService implements DoctorUseCase {

    private final DoctorPersistencePort doctorPersistencePort;
    private final DoctorResponseMapper responseMapper;
    private final Clock clock;

    @Override
    @Transactional
    public Mono<DoctorResponseDto> register(Caller caller, DoctorProfileRequestDto request) {
        log.debug("Registering doctor");
        return Mono.defer(() -> {
                    Doctor candidate;
                    try {
                        candidate = Doctor.register(caller.userId(), request.fullName(), request.specialty());
                    } catch (AppException e) {
                        log.warn("Doctor registration rejected: code={}", e.getErrorCode());
                        return Mono.<Doctor>error(e);
                    }
                    return doctorPersistencePort.create(candidate);
                })
                .map(responseMapper::toDto)
                .doOnSuccess(saved -> log.info("Doctor registered: id={}", saved.id()))
                .doOnError(e -> log.debug("Registering doctor failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<DoctorResponseDto> getOwn(Caller caller) {
        log.debug("Reading own doctor profile");
        return own(caller)
                .map(responseMapper::toDto)
                .doOnError(e -> log.debug("Reading own doctor profile failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional
    public Mono<DoctorResponseDto> updateOwn(Caller caller, DoctorProfileRequestDto request) {
        log.debug("Updating own doctor profile");
        return own(caller)
                .flatMap(doctor -> {
                    Doctor changed;
                    try {
                        changed = doctor.withProfile(request.fullName(), request.specialty());
                    } catch (AppException e) {
                        log.warn("Doctor profile update rejected: id={}, code={}", doctor.getId(), e.getErrorCode());
                        return Mono.<Doctor>error(e);
                    }
                    return doctorPersistencePort.updateProfile(changed);
                })
                .map(responseMapper::toDto)
                .doOnSuccess(saved -> log.info("Doctor profile updated: id={}", saved.id()))
                .doOnError(e -> log.debug("Updating own doctor profile failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional
    public Mono<Void> deleteOwn(Caller caller) {
        log.debug("Deleting own doctor profile");
        return own(caller)
                .flatMap(doctor -> doctorPersistencePort.softDelete(doctor.getId(), Instant.now(clock))
                        .doOnSuccess(done -> log.info("Doctor profile deleted: id={}", doctor.getId())))
                .doOnError(e -> log.debug("Deleting own doctor profile failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<DoctorPageDto> listDirectory(String specialty, int page, int size) {
        log.debug("Listing doctor directory: page={}, size={}", page, size);
        String filter = specialty == null || specialty.isBlank() ? null : specialty.strip();
        return doctorPersistencePort.findLivePage(filter, page, size)
                .map(responseMapper::toSummary)
                .collectList()
                .zipWith(doctorPersistencePort.countLive(filter), DoctorPageDto::new)
                .doOnSuccess(found -> log.debug("Listed doctor directory: count={}", found.items().size()))
                .doOnError(e -> log.debug("Listing doctor directory failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<DoctorSummaryDto> getFromDirectory(UUID id) {
        log.debug("Reading doctor from directory: id={}", id);
        return doctorPersistencePort.findLiveById(id)
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Doctor not found in directory: id={}", id);
                    return Mono.error(new AppException(ErrorCode.DOCTOR_NOT_FOUND));
                }))
                .map(responseMapper::toSummary)
                .doOnError(e -> log.debug("Reading doctor from directory failed: id={}, error={}", id, ErrorCodes.of(e)));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<DoctorRefDto> findByIdentity(String userId) {
        return doctorPersistencePort.findLiveByUserId(userId).map(doctor -> new DoctorRefDto(doctor.getId()));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<DoctorRefDto> findLive(UUID id) {
        return doctorPersistencePort.findLiveById(id).map(doctor -> new DoctorRefDto(doctor.getId()));
    }

    private Mono<Doctor> own(Caller caller) {
        return doctorPersistencePort.findLiveByUserId(caller.userId())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Doctor profile not found for the caller");
                    return Mono.error(new AppException(ErrorCode.DOCTOR_NOT_FOUND));
                }));
    }
}
