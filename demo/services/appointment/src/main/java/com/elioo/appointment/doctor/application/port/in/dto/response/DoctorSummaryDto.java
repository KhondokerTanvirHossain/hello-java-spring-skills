package com.elioo.appointment.doctor.application.port.in.dto.response;

import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;

/** A doctor as the directory shows them to patients: who, and what they practise. */
@Schema(description = "A doctor in the directory.")
public record DoctorSummaryDto(
        UUID id,
        String fullName,
        String specialty) {
}
