package com.elioo.reporting.appointment.application.port.in;

import java.time.LocalDate;
import java.util.List;

import com.elioo.reporting.appointment.application.port.in.dto.response.DailyCountResponseDto;

import reactor.core.publisher.Mono;

/**
 * Reports read from this service's copy of the appointments (GUIDE §16): eventually consistent, as
 * the copy is, and never a decision that needs appointment's latest state.
 */
public interface AppointmentReportUseCase {

    /** Admin only. Counts live copies with status REQUESTED or CONFIRMED per doctor per UTC day of startsAt,
     *  from..to inclusive; to before from, or a span over 31 days, is FIELD_INVALID. Ordered by day, then doctorId. */
    Mono<List<DailyCountResponseDto>> dailyCounts(LocalDate from, LocalDate to);
}
