package com.elioo.appointment.appointment.application.port.in.dto.response;

import java.time.Instant;
import java.util.UUID;

import com.elioo.appointment.appointment.domain.AppointmentStatus;

import io.swagger.v3.oas.annotations.media.Schema;

/** An appointment as its patient and its doctor see it (GUIDE §6). */
@Schema(description = "An appointment.")
public record AppointmentResponseDto(
        UUID id,
        UUID patientId,
        UUID doctorId,
        Instant startsAt,
        String reason,
        AppointmentStatus status,
        Instant createdAt,
        Instant updatedAt) {
}
