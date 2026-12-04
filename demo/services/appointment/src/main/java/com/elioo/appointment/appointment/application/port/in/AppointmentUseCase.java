package com.elioo.appointment.appointment.application.port.in;

import java.util.UUID;

import com.elioo.appointment.appointment.application.port.in.dto.request.RequestAppointmentRequestDto;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentPageDto;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentResponseDto;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.security.Caller;

import reactor.core.publisher.Mono;

/**
 * The appointment slice's contract (GUIDE §4, §6). Two sides, each scoped to the caller:
 *
 * <ul>
 *   <li>a patient requests, lists, reads and cancels their own appointments;</li>
 *   <li>a doctor lists, reads, accepts and declines the appointments addressed to them.</li>
 * </ul>
 *
 * <p>An appointment that is not the caller's is {@code APPOINTMENT_NOT_FOUND}, never 403. A change
 * the status does not allow, or one that lost a race with another change, is
 * {@code APPOINTMENT_STATUS_CONFLICT}.
 */
public interface AppointmentUseCase {

    /**
     * The calling patient asks {@code doctorId} for an appointment; it starts as REQUESTED.
     * Idempotent (GUIDE §9, accepted: P44): a retry with the same {@code key} and request answers the
     * appointment the first one booked, re-read as it is now, and writes nothing.
     */
    Mono<AppointmentResponseDto> request(Caller caller, RequestAppointmentRequestDto request, IdempotencyKey key);

    /** The calling patient's appointments, latest start first; {@code status} may be null. */
    Mono<AppointmentPageDto> listOwn(Caller caller, AppointmentStatus status, int page, int size);

    Mono<AppointmentResponseDto> getOwn(Caller caller, UUID id);

    /** The calling patient cancels a REQUESTED or CONFIRMED appointment. */
    Mono<AppointmentResponseDto> cancelOwn(Caller caller, UUID id);

    /** The appointments addressed to the calling doctor, latest start first; {@code status} may be null. */
    Mono<AppointmentPageDto> listForDoctor(Caller caller, AppointmentStatus status, int page, int size);

    Mono<AppointmentResponseDto> getForDoctor(Caller caller, UUID id);

    /** The calling doctor accepts a REQUESTED appointment: it becomes CONFIRMED. */
    Mono<AppointmentResponseDto> accept(Caller caller, UUID id);

    /** The calling doctor declines a REQUESTED appointment. */
    Mono<AppointmentResponseDto> decline(Caller caller, UUID id);
}
