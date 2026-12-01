package com.elioo.appointment.patient.application.port.in;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.patient.application.port.in.dto.request.PatientProfileRequestDto;
import com.elioo.appointment.patient.application.port.in.dto.response.PatientRefDto;
import com.elioo.appointment.patient.application.port.in.dto.response.PatientResponseDto;

/**
 * The patient slice's contract (GUIDE §4, §6). A caller manages only their own profile: every
 * method takes the {@link Caller}, never an id. Other slices use {@link #findByIdentity}. Plain
 * return types: each request runs on its own virtual thread, and a failure is thrown.
 */
public interface PatientUseCase {

    /** Registers the caller's profile; {@code CONFLICT} when they already have one. */
    PatientResponseDto register(Caller caller, PatientProfileRequestDto request);

    /** The caller's profile; {@code PATIENT_NOT_FOUND} when they have none. */
    PatientResponseDto getOwn(Caller caller);

    /** Replaces the caller's name and date of birth. */
    PatientResponseDto updateOwn(Caller caller, PatientProfileRequestDto request);

    /** Soft-deletes the caller's profile. */
    void deleteOwn(Caller caller);

    /**
     * The live patient for a token subject, as a reference other slices may hold;
     * {@code PATIENT_NOT_FOUND} when there is none.
     */
    PatientRefDto findByIdentity(String userId);
}
