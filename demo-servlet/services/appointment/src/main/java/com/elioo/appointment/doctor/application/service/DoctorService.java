package com.elioo.appointment.doctor.application.service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.application.mapper.DoctorResponseMapper;
import com.elioo.appointment.doctor.application.port.in.DoctorUseCase;
import com.elioo.appointment.doctor.application.port.in.dto.request.DoctorProfileRequestDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorRefDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorResponseDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;
import com.elioo.appointment.doctor.application.port.out.DoctorPersistencePort;
import com.elioo.appointment.doctor.domain.Doctor;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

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
    public DoctorResponseDto register(Caller caller, DoctorProfileRequestDto request) {
        log.debug("Registering doctor");
        try {
            Doctor candidate;
            try {
                candidate = Doctor.register(caller.userId(), request.fullName(), request.specialty());
            } catch (AppException e) {
                log.warn("Doctor registration rejected: code={}", e.getErrorCode());
                throw e;
            }
            DoctorResponseDto saved = responseMapper.toDto(doctorPersistencePort.create(candidate));
            log.info("Doctor registered: id={}", saved.id());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Registering doctor failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public DoctorResponseDto getOwn(Caller caller) {
        log.debug("Reading own doctor profile");
        try {
            return responseMapper.toDto(own(caller));
        } catch (RuntimeException e) {
            log.debug("Reading own doctor profile failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    @Transactional
    public DoctorResponseDto updateOwn(Caller caller, DoctorProfileRequestDto request) {
        log.debug("Updating own doctor profile");
        try {
            Doctor doctor = own(caller);
            Doctor changed;
            try {
                changed = doctor.withProfile(request.fullName(), request.specialty());
            } catch (AppException e) {
                log.warn("Doctor profile update rejected: id={}, code={}", doctor.getId(), e.getErrorCode());
                throw e;
            }
            DoctorResponseDto saved = responseMapper.toDto(doctorPersistencePort.updateProfile(changed));
            log.info("Doctor profile updated: id={}", saved.id());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Updating own doctor profile failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    @Transactional
    public void deleteOwn(Caller caller) {
        log.debug("Deleting own doctor profile");
        try {
            Doctor doctor = own(caller);
            doctorPersistencePort.softDelete(doctor.getId(), Instant.now(clock));
            log.info("Doctor profile deleted: id={}", doctor.getId());
        } catch (RuntimeException e) {
            log.debug("Deleting own doctor profile failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public Page<DoctorSummaryDto> listDirectory(String specialty, Pageable pageable) {
        log.debug("Listing doctor directory: page={}, size={}", pageable.getPageNumber(), pageable.getPageSize());
        try {
            String filter = specialty == null || specialty.isBlank() ? null : specialty.strip();
            Page<DoctorSummaryDto> page = doctorPersistencePort.findLivePage(filter, pageable).map(responseMapper::toSummary);
            log.debug("Listed doctor directory: count={}", page.getNumberOfElements());
            return page;
        } catch (RuntimeException e) {
            log.debug("Listing doctor directory failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public DoctorSummaryDto getFromDirectory(UUID id) {
        log.debug("Reading doctor from directory: id={}", id);
        try {
            return responseMapper.toSummary(live(id));
        } catch (RuntimeException e) {
            log.debug("Reading doctor from directory failed: id={}, error={}", id, ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public DoctorRefDto findByIdentity(String userId) {
        return new DoctorRefDto(doctorPersistencePort.findLiveByUserId(userId)
                .orElseThrow(() -> {
                    log.warn("Doctor profile not found for the caller");
                    return new AppException(ErrorCode.DOCTOR_NOT_FOUND);
                })
                .getId());
    }

    @Transactional(readOnly = true)
    @Override
    public DoctorRefDto findLive(UUID id) {
        return new DoctorRefDto(live(id).getId());
    }

    private Doctor live(UUID id) {
        return doctorPersistencePort.findLiveById(id)
                .orElseThrow(() -> {
                    log.warn("Doctor not found: id={}", id);
                    return new AppException(ErrorCode.DOCTOR_NOT_FOUND);
                });
    }

    private Doctor own(Caller caller) {
        return doctorPersistencePort.findLiveByUserId(caller.userId())
                .orElseThrow(() -> {
                    log.warn("Doctor profile not found for the caller");
                    return new AppException(ErrorCode.DOCTOR_NOT_FOUND);
                });
    }
}
