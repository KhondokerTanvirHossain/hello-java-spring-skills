package com.elioo.appointment.doctor.application.mapper;

import org.mapstruct.Mapper;

import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorResponseDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;
import com.elioo.appointment.doctor.domain.Doctor;

/** Domain → response DTOs (GUIDE §9, decided: D9). An unmapped component fails the compile. */
@Mapper
public interface DoctorResponseMapper {

    DoctorResponseDto toDto(Doctor doctor);

    DoctorSummaryDto toSummary(Doctor doctor);
}
