package com.elioo.reporting.appointment.domain;

import java.time.LocalDate;
import java.util.UUID;

/**
 * How many live appointments one doctor has on one UTC day (GUIDE §5), as the report counts them
 * from the copies: the ones still REQUESTED or CONFIRMED. A value read from the copy, never stored.
 *
 * @param doctorId the doctor
 * @param day      the UTC day of the appointments' start
 * @param count    how many, from 1
 */
public record DailyCount(UUID doctorId, LocalDate day, long count) {
}
