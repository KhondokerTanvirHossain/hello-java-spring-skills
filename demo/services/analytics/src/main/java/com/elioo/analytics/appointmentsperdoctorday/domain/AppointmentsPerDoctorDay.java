package com.elioo.analytics.appointmentsperdoctorday.domain;

import java.time.LocalDate;
import java.util.UUID;

/**
 * One row of the report: the appointments a doctor has on a day (P52). The day is a UTC date. A row the refresh
 * writes is always valid, so there is no factory: the report table's CHECK holds the rule.
 *
 * @param tenantId     the tenant the row belongs to; null in a service without tenancy
 * @param day          the UTC day of the appointment's start
 * @param doctorId     the doctor
 * @param appointments how many appointments the doctor has that day
 */
public record AppointmentsPerDoctorDay(String tenantId, LocalDate day, UUID doctorId, int appointments) {
}
