package com.elioo.appointment.appointment.application.port.in;

import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import com.elioo.appointment.appointment.application.port.in.dto.request.RequestAppointmentRequestDto;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentResponseDto;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.security.Caller;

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
 * {@code APPOINTMENT_STATUS_CONFLICT}. Plain return types: each request runs on its own virtual
 * thread, and a failure is thrown.
 */
public interface AppointmentUseCase {

    /**
     * The calling patient asks {@code doctorId} for an appointment; it starts as REQUESTED.
     * Idempotent (GUIDE §9, accepted: P44): a retry with the same {@code key} and request answers the
     * appointment the first one booked, re-read as it is now, and writes nothing.
     */
    AppointmentResponseDto request(Caller caller, RequestAppointmentRequestDto request, IdempotencyKey key);

    /** One page of the calling patient's appointments, latest start first; {@code status} may be null. */
    Page<AppointmentResponseDto> listOwn(Caller caller, AppointmentStatus status, Pageable pageable);

    AppointmentResponseDto getOwn(Caller caller, UUID id);

    /** The calling patient cancels a REQUESTED or CONFIRMED appointment. */
    AppointmentResponseDto cancelOwn(Caller caller, UUID id);

    /** One page of the appointments addressed to the calling doctor, latest start first; {@code status} may be null. */
    Page<AppointmentResponseDto> listForDoctor(Caller caller, AppointmentStatus status, Pageable pageable);

    AppointmentResponseDto getForDoctor(Caller caller, UUID id);

    /** The calling doctor accepts a REQUESTED appointment: it becomes CONFIRMED. */
    AppointmentResponseDto accept(Caller caller, UUID id);

    /** The calling doctor declines a REQUESTED appointment. */
    AppointmentResponseDto decline(Caller caller, UUID id);
}
