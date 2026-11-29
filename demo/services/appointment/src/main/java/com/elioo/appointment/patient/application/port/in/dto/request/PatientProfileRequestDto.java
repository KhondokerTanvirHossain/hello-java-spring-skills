package com.elioo.appointment.patient.application.port.in.dto.request;

import java.time.LocalDate;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A patient's own profile, to register or to replace (GUIDE §6). Shape only; the rules are the
 * domain's ({@code Patient.register}, {@code Patient.withProfile}).
 */
public record PatientProfileRequestDto(

        @Schema(description = "Full name, 1 to 120 characters.", example = "Rahim Uddin")
        @NotBlank(message = "Full name is required")
        @Size(max = 120, message = "Full name is at most 120 characters")
        String fullName,

        @Schema(description = "Date of birth, ISO-8601; not in the future.", example = "1990-04-12")
        @NotNull(message = "Date of birth is required")
        LocalDate dateOfBirth

) {
}
