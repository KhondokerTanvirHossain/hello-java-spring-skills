package com.elioo.appointment.appointment.adapter.in.controller;

import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.appointment.application.port.in.AppointmentUseCase;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentResponseDto;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.PaginationMeta;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.ErrorCodes;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The appointments addressed to the calling doctor.
 *
 * <ul>
 *   <li>GET  /api/v1/appointment/doctor/appointments?status=&amp;page=&amp;size= - list them</li>
 *   <li>GET  /api/v1/appointment/doctor/appointments/{id} - one of them</li>
 *   <li>POST /api/v1/appointment/doctor/appointments/{id}/accept - REQUESTED becomes CONFIRMED</li>
 *   <li>POST /api/v1/appointment/doctor/appointments/{id}/decline - REQUESTED becomes DECLINED</li>
 * </ul>
 *
 * <p>The {@link Caller} is the verified token's subject (GUIDE §6). HTTP binding only; plain return
 * types, the request runs on its own virtual thread.
 */
@RestController
@RequestMapping("/api/v1/appointment/doctor/appointments")
@Tag(name = "Doctor appointments", description = "Read, accept and decline the appointments addressed to the caller")
@RequiredArgsConstructor
@Slf4j
public class DoctorAppointmentController {

    private final AppointmentUseCase useCase;

    @Operation(summary = "List the appointments addressed to the caller",
        description = "Latest start first, one page at a time (size 1 to 100); status narrows the list "
            + "(REQUESTED for the ones waiting on the caller).")
    @GetMapping
    public ResponseEntity<ApiResponse<List<AppointmentResponseDto>>> list(
            @Parameter(hidden = true) Caller caller,
            @RequestParam(value = "status", required = false) AppointmentStatus status,
            @RequestParam(value = "page", defaultValue = "0") @Min(0) int page,
            @RequestParam(value = "size", defaultValue = "20") @Min(1) @Max(100) int size) {
        log.debug("GET /doctor/appointments page={}, size={}", page, size);
        try {
            Page<AppointmentResponseDto> found = useCase.listForDoctor(caller, status, PageRequest.of(page, size));
            ResponseEntity<ApiResponse<List<AppointmentResponseDto>>> response = ResponseEntity.ok(
                ApiResponse.ok(found.getContent(), "Appointments retrieved successfully",
                    PaginationMeta.of(page, size, found.getTotalElements())));
            log.debug("GET /doctor/appointments done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("GET /doctor/appointments failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Read one appointment addressed to the caller",
        description = "404 APPOINTMENT_NOT_FOUND for one addressed to another doctor, never 403.")
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<AppointmentResponseDto>> get(
            @Parameter(hidden = true) Caller caller,
            @PathVariable("id") UUID id) {
        log.debug("GET /doctor/appointments/{id} id={}", id);
        try {
            ResponseEntity<ApiResponse<AppointmentResponseDto>> response =
                ResponseEntity.ok(ApiResponse.ok(useCase.getForDoctor(caller, id), "Appointment retrieved successfully"));
            log.debug("GET /doctor/appointments/{id} done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("GET /doctor/appointments/{id} failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Accept an appointment",
        description = "REQUESTED becomes CONFIRMED; 409 APPOINTMENT_STATUS_CONFLICT from any other status.")
    @PostMapping("/{id}/accept")
    public ResponseEntity<ApiResponse<AppointmentResponseDto>> accept(
            @Parameter(hidden = true) Caller caller,
            @PathVariable("id") UUID id) {
        log.debug("POST /doctor/appointments/{id}/accept id={}", id);
        try {
            ResponseEntity<ApiResponse<AppointmentResponseDto>> response =
                ResponseEntity.ok(ApiResponse.ok(useCase.accept(caller, id), "Appointment confirmed successfully"));
            log.debug("POST /doctor/appointments/{id}/accept done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("POST /doctor/appointments/{id}/accept failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Decline an appointment",
        description = "REQUESTED becomes DECLINED; 409 APPOINTMENT_STATUS_CONFLICT from any other status.")
    @PostMapping("/{id}/decline")
    public ResponseEntity<ApiResponse<AppointmentResponseDto>> decline(
            @Parameter(hidden = true) Caller caller,
            @PathVariable("id") UUID id) {
        log.debug("POST /doctor/appointments/{id}/decline id={}", id);
        try {
            ResponseEntity<ApiResponse<AppointmentResponseDto>> response =
                ResponseEntity.ok(ApiResponse.ok(useCase.decline(caller, id), "Appointment declined successfully"));
            log.debug("POST /doctor/appointments/{id}/decline done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("POST /doctor/appointments/{id}/decline failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }
}
