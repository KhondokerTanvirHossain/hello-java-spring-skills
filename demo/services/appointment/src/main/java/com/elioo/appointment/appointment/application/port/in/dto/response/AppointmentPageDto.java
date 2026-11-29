package com.elioo.appointment.appointment.application.port.in.dto.response;

import java.util.List;

/** One page of appointments and the number on every page together. */
public record AppointmentPageDto(List<AppointmentResponseDto> items, long totalElements) {
}
