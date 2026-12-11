package com.elioo.analytics.appointmentsperdoctorday.application.port.in;

import java.util.List;
import java.util.UUID;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.dto.response.AppointmentsPerDoctorDayResponseDto;
import com.elioo.analytics.appointmentsperdoctorday.domain.ReportRange;
import com.elioo.analytics.core.security.Caller;

import reactor.core.publisher.Mono;

/**
 * What the report offers (GUIDE §4, §6, P52): the appointments each doctor has on each UTC day, for the viewer's
 * own tenant or, for an admin, any tenant. Rows come back ordered by day, then doctor. Takes and returns DTOs, never
 * domain rows. The {@link Caller} is the verified caller; unit tests build one directly.
 */
public interface AppointmentsPerDoctorDayUseCase {

    /**
     * The viewer's report. With tenancy it is the caller's own tenant, and a caller with none is refused with
     * {@code AUTH_FORBIDDEN}; without tenancy there is one report. Rows never carry a tenantId.
     *
     * @param doctorId one doctor only; null for all
     */
    Mono<List<AppointmentsPerDoctorDayResponseDto>> forViewer(Caller caller, ReportRange range, UUID doctorId);

    /**
     * The admin's report. With tenancy: the named tenant, or every tenant when {@code tenantId} is null, and the
     * rows name theirs; a {@code tenantId} that is no slug is {@code FIELD_INVALID}. Without tenancy there is one
     * report and {@code tenantId} is ignored.
     *
     * @param doctorId one doctor only; null for all
     * @param tenantId one tenant only; null for all
     */
    Mono<List<AppointmentsPerDoctorDayResponseDto>> forAdmin(Caller caller, ReportRange range, UUID doctorId, String tenantId);
}
