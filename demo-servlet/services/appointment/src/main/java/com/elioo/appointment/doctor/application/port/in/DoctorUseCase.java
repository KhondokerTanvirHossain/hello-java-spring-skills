package com.elioo.appointment.doctor.application.port.in;

import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.doctor.application.port.in.dto.request.DoctorProfileRequestDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorRefDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorResponseDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;

/**
 * The doctor slice's contract (GUIDE §4, §6): a doctor manages their own profile by the
 * {@link Caller}; anyone with a patient token reads the directory; other slices use the references.
 * Plain return types: each request runs on its own virtual thread, and a failure is thrown.
 */
public interface DoctorUseCase {

    /** Registers the caller's doctor profile; {@code CONFLICT} when they already have one. */
    DoctorResponseDto register(Caller caller, DoctorProfileRequestDto request);

    /** The caller's doctor profile; {@code DOCTOR_NOT_FOUND} when they have none. */
    DoctorResponseDto getOwn(Caller caller);

    /** Replaces the caller's name and specialty. */
    DoctorResponseDto updateOwn(Caller caller, DoctorProfileRequestDto request);

    /** Soft-deletes the caller's doctor profile; they disappear from the directory. */
    void deleteOwn(Caller caller);

    /** One page of live doctors, by name; {@code specialty} narrows it when given. */
    Page<DoctorSummaryDto> listDirectory(String specialty, Pageable pageable);

    /** One live doctor from the directory; {@code DOCTOR_NOT_FOUND} otherwise. */
    DoctorSummaryDto getFromDirectory(UUID id);

    /** The live doctor for a token subject, as a reference; {@code DOCTOR_NOT_FOUND} when none. */
    DoctorRefDto findByIdentity(String userId);

    /** The live doctor with this id, as a reference; {@code DOCTOR_NOT_FOUND} when none. */
    DoctorRefDto findLive(UUID id);
}
