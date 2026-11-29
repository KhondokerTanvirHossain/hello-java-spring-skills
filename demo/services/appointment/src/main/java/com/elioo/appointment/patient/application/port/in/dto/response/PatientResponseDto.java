package com.elioo.appointment.patient.application.port.in.dto.response;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;

/** The caller's own patient profile (GUIDE §6). */
@Schema(description = "A patient's own profile.")
public record PatientResponseDto(
        UUID id,
        String fullName,
        LocalDate dateOfBirth,
        Instant createdAt,
        Instant updatedAt) {
}
