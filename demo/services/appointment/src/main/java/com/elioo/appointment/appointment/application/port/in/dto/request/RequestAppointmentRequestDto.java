package com.elioo.appointment.appointment.application.port.in.dto.request;

import java.time.Instant;
import java.util.UUID;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A patient's request for an appointment (GUIDE §6). Shape only: "starts in the future" is the
 * domain's rule ({@code Appointment.request}), checked against the injected Clock, not here.
 */
public record RequestAppointmentRequestDto(

        @Schema(description = "The doctor to see, from the directory.", example = "0195c3a0-0000-7000-8000-000000000002")
        @NotNull(message = "Doctor is required")
        UUID doctorId,

        @Schema(description = "When the appointment starts, ISO-8601 instant; any day, any time in the future.",
                example = "2026-12-03T09:30:00Z")
        @NotNull(message = "Start time is required")
        Instant startsAt,

        @Schema(description = "Why the patient wants to be seen, at most 500 characters. Health data.",
                example = "Follow-up on blood pressure")
        @Size(max = 500, message = "Reason is at most 500 characters")
        String reason

) {
}
