package com.elioo.appointment.doctor.application.port.in;

import java.util.UUID;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.doctor.application.port.in.dto.request.DoctorProfileRequestDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorPageDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorRefDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorResponseDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;

import reactor.core.publisher.Mono;

/**
 * The doctor slice's contract (GUIDE §4, §6): a doctor manages their own profile by the
 * {@link Caller}; anyone with a patient token reads the directory; other slices use the references.
 */
public interface DoctorUseCase {

    /** Registers the caller's doctor profile; {@code CONFLICT} when they already have one. */
    Mono<DoctorResponseDto> register(Caller caller, DoctorProfileRequestDto request);

    /** The caller's doctor profile; {@code DOCTOR_NOT_FOUND} when they have none. */
    Mono<DoctorResponseDto> getOwn(Caller caller);

    /** Replaces the caller's name and specialty. */
    Mono<DoctorResponseDto> updateOwn(Caller caller, DoctorProfileRequestDto request);

    /** Soft-deletes the caller's doctor profile; they disappear from the directory. */
    Mono<Void> deleteOwn(Caller caller);

    /** One page of live doctors, by name; {@code specialty} narrows it when given. */
    Mono<DoctorPageDto> listDirectory(String specialty, int page, int size);

    /** One live doctor from the directory; {@code DOCTOR_NOT_FOUND} otherwise. */
    Mono<DoctorSummaryDto> getFromDirectory(UUID id);

    /** The live doctor for a token subject, as a reference; empty when none. */
    Mono<DoctorRefDto> findByIdentity(String userId);

    /** The live doctor with this id, as a reference; empty when none. */
    Mono<DoctorRefDto> findLive(UUID id);
}
