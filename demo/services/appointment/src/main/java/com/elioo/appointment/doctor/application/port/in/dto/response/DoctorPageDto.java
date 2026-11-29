package com.elioo.appointment.doctor.application.port.in.dto.response;

import java.util.List;

/** One page of the doctor directory and the number of doctors on every page together. */
public record DoctorPageDto(List<DoctorSummaryDto> items, long totalElements) {
}
