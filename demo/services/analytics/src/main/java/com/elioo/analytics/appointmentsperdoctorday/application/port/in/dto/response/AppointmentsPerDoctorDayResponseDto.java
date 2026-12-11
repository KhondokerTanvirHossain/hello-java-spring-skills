package com.elioo.analytics.appointmentsperdoctorday.application.port.in.dto.response;

import java.time.LocalDate;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * One row of the appointments-per-doctor-day report, as the API returns it (GUIDE §6). A record (decided: D5).
 * {@code tenantId} is set only on the admin route of a service with tenancy, and left out of the JSON otherwise.
 */
@Schema(description = "The appointments a doctor has on a day.")
public record AppointmentsPerDoctorDayResponseDto(
        LocalDate day,
        UUID doctorId,
        int appointments,
        @JsonInclude(JsonInclude.Include.NON_NULL) String tenantId) {
}
