package com.elioo.appointment.appointment.application.mapper;

import org.mapstruct.Mapper;

import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentResponseDto;
import com.elioo.appointment.appointment.domain.Appointment;

/** Domain → response DTO (GUIDE §9, decided: D9). An unmapped component fails the compile. */
@Mapper
public interface AppointmentResponseMapper {

    AppointmentResponseDto toDto(Appointment appointment);
}
