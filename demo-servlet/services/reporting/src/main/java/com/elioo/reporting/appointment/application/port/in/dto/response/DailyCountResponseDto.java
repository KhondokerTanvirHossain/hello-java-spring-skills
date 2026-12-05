package com.elioo.reporting.appointment.application.port.in.dto.response;

import java.time.LocalDate;
import java.util.UUID;

/**
 * One line of the daily counts: a doctor's live (REQUESTED or CONFIRMED) appointments on one UTC day.
 *
 * @param doctorId the doctor
 * @param day      the UTC day of the appointments' start
 * @param count    how many
 */
public record DailyCountResponseDto(UUID doctorId, LocalDate day, long count) {
}
