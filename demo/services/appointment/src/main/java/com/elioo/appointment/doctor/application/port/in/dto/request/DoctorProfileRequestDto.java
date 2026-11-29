package com.elioo.appointment.doctor.application.port.in.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import io.swagger.v3.oas.annotations.media.Schema;

/** A doctor's own profile, to register or to replace (GUIDE §6). Shape only; the rules are the domain's. */
public record DoctorProfileRequestDto(

        @Schema(description = "Full name, 1 to 120 characters.", example = "Dr. Nusrat Jahan")
        @NotBlank(message = "Full name is required")
        @Size(max = 120, message = "Full name is at most 120 characters")
        String fullName,

        @Schema(description = "Specialty, 1 to 80 characters.", example = "Cardiology")
        @NotBlank(message = "Specialty is required")
        @Size(max = 80, message = "Specialty is at most 80 characters")
        String specialty

) {
}
