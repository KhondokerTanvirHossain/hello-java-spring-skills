package com.elioo.appointment.doctor.application.port.in.dto.response;

import java.time.Instant;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;

/** The caller's own doctor profile (GUIDE §6). */
@Schema(description = "A doctor's own profile.")
public record DoctorResponseDto(
        UUID id,
        String fullName,
        String specialty,
        Instant createdAt,
        Instant updatedAt) {
}
