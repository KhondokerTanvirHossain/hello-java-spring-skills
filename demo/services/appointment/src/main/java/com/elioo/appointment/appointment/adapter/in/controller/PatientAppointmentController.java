package com.elioo.appointment.appointment.adapter.in.controller;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.appointment.application.port.in.AppointmentUseCase;
import com.elioo.appointment.appointment.application.port.in.dto.request.RequestAppointmentRequestDto;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentResponseDto;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.PaginationMeta;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.ErrorCodes;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * A patient's own appointments.
 *
 * <ul>
 *   <li>POST /api/v1/appointment/patient/appointments - request one</li>
 *   <li>GET  /api/v1/appointment/patient/appointments?status=&amp;page=&amp;size= - list the caller's</li>
 *   <li>GET  /api/v1/appointment/patient/appointments/{id} - one of the caller's</li>
 *   <li>POST /api/v1/appointment/patient/appointments/{id}/cancel - cancel it</li>
 * </ul>
 *
 * <p>The {@link Caller} is the verified token's subject (GUIDE §6). Requesting one is idempotent
 * (GUIDE §6, accepted: P44): it needs an {@code Idempotency-Key} header, a UUID per user action that
 * the client resends unchanged on a retry, and the retry answers the first appointment instead of
 * booking a second; without the header it is 400 {@code FIELD_REQUIRED}. HTTP binding only.
 */
@RestController
@RequestMapping("/api/v1/appointment/patient/appointments")
@Tag(name = "Patient appointments", description = "Request, read and cancel one's own appointments")
@RequiredArgsConstructor
@Slf4j
public class PatientAppointmentController {

    private final AppointmentUseCase useCase;

    @Operation(summary = "Request an appointment",
        description = "Any day, any time in the future; starts as REQUESTED. 400 APPOINTMENT_START_NOT_IN_FUTURE; "
            + "404 PATIENT_NOT_FOUND (no profile) or DOCTOR_NOT_FOUND.",
        parameters = @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true,
            description = "A UUID per user action; resend the same one on a retry"))
    @PostMapping
    public Mono<ResponseEntity<ApiResponse<AppointmentResponseDto>>> request(
            @Parameter(hidden = true) Caller caller,
            @Parameter(hidden = true) IdempotencyKey key,
            @Valid @RequestBody RequestAppointmentRequestDto request) {
        log.debug("POST /patient/appointments");
        return useCase.request(caller, request, key.withCommand(request))
            .map(created -> ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.created(created, "Appointment requested successfully")))
            .doOnSuccess(response -> log.debug("POST /patient/appointments done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("POST /patient/appointments failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "List the caller's appointments",
        description = "Latest start first, one page at a time (size 1 to 100); status narrows the list.")
    @GetMapping
    public Mono<ResponseEntity<ApiResponse<List<AppointmentResponseDto>>>> listOwn(
            @Parameter(hidden = true) Caller caller,
            @RequestParam(value = "status", required = false) AppointmentStatus status,
            @RequestParam(value = "page", defaultValue = "0") @Min(0) int page,
            @RequestParam(value = "size", defaultValue = "20") @Min(1) @Max(100) int size) {
        log.debug("GET /patient/appointments page={}, size={}", page, size);
        return useCase.listOwn(caller, status, page, size)
            .map(found -> ResponseEntity.ok(ApiResponse.ok(found.items(), "Appointments retrieved successfully",
                PaginationMeta.of(page, size, found.totalElements()))))
            .doOnSuccess(response -> log.debug("GET /patient/appointments done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("GET /patient/appointments failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "Read one of the caller's appointments",
        description = "404 APPOINTMENT_NOT_FOUND for an id that is not the caller's, never 403.")
    @GetMapping("/{id}")
    public Mono<ResponseEntity<ApiResponse<AppointmentResponseDto>>> getOwn(
            @Parameter(hidden = true) Caller caller,
            @PathVariable("id") UUID id) {
        log.debug("GET /patient/appointments/{id} id={}", id);
        return useCase.getOwn(caller, id)
            .map(found -> ResponseEntity.ok(ApiResponse.ok(found, "Appointment retrieved successfully")))
            .doOnSuccess(response -> log.debug("GET /patient/appointments/{id} done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("GET /patient/appointments/{id} failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "Cancel one of the caller's appointments",
        description = "REQUESTED or CONFIRMED becomes CANCELLED; 409 APPOINTMENT_STATUS_CONFLICT otherwise.")
    @PostMapping("/{id}/cancel")
    public Mono<ResponseEntity<ApiResponse<AppointmentResponseDto>>> cancelOwn(
            @Parameter(hidden = true) Caller caller,
            @PathVariable("id") UUID id) {
        log.debug("POST /patient/appointments/{id}/cancel id={}", id);
        return useCase.cancelOwn(caller, id)
            .map(cancelled -> ResponseEntity.ok(ApiResponse.ok(cancelled, "Appointment cancelled successfully")))
            .doOnSuccess(response -> log.debug("POST /patient/appointments/{id}/cancel done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("POST /patient/appointments/{id}/cancel failed: error={}", ErrorCodes.of(e)));
    }
}
