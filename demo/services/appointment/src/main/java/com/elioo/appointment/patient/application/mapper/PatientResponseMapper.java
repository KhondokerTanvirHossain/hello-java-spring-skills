package com.elioo.appointment.patient.application.mapper;

import org.mapstruct.Mapper;

import com.elioo.appointment.patient.application.port.in.dto.response.PatientResponseDto;
import com.elioo.appointment.patient.domain.Patient;

/** Domain → response DTO (GUIDE §9, decided: D9). An unmapped component fails the compile. */
@Mapper
public interface PatientResponseMapper {

    PatientResponseDto toDto(Patient patient);
}
