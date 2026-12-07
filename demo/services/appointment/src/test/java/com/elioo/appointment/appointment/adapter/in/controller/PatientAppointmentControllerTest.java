package com.elioo.appointment.appointment.adapter.in.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockJwt;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.appointment.appointment.application.port.in.AppointmentUseCase;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentPageDto;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentResponseDto;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.adapter.in.web.GlobalExceptionHandler;
import com.elioo.appointment.core.config.ClockConfig;
import com.elioo.appointment.core.config.LoggingConfig;
import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.idempotency.IdempotencyWebConfig;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerWebConfig;
import com.elioo.appointment.core.security.SecurityConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import reactor.core.publisher.Mono;

/** HTTP binding with the real security chain and error handler; the use case is mocked (GUIDE §6, §11). */
@WebFluxTest(controllers = PatientAppointmentController.class,
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class, IdempotencyWebConfig.class})
@DisplayName("PatientAppointmentController")
class PatientAppointmentControllerTest {

    private static final String URI = "/api/v1/appointment/patient/appointments";
    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final String KEY = "0b7c6f1e-8d2a-4c11-9f3e-5a6b7c8d9e0f";

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    private AppointmentUseCase useCase;

    @MockitoBean
    private ReactiveJwtDecoder jwtDecoder;

    private WebTestClient as(String role) {
        return webTestClient.mutateWith(mockJwt().jwt(jwt -> jwt.subject("user-p"))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static AppointmentResponseDto response(AppointmentStatus status) {
        return new AppointmentResponseDto(ID, null, DOCTOR_ID, Instant.parse("2026-12-03T09:30:00Z"), null, status, null, null);
    }

    @Nested
    @DisplayName("POST")
    class Request {

        @Test
        @DisplayName("answers 201 with the REQUESTED appointment in the envelope")
        void created() {
            when(useCase.request(any(Caller.class), any(), any(IdempotencyKey.class)))
                    .thenReturn(Mono.just(response(AppointmentStatus.REQUESTED)));

            as("PATIENT").post().uri(URI)
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
                            { "doctorId": "00000000-0000-7000-8000-000000000002", "startsAt": "2026-12-03T09:30:00Z" }
                            """)
                    .exchange()
                    .expectStatus().isCreated()
                    .expectBody()
                    .jsonPath("$.success").isEqualTo(true)
                    .jsonPath("$.data.status").isEqualTo("REQUESTED");
        }

        @Test
        @DisplayName("a body without a doctor is 400 FIELD_INVALID and never reaches the use case")
        void missingDoctorIs400() {
            as("PATIENT").post().uri(URI)
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
                            { "startsAt": "2026-12-03T09:30:00Z" }
                            """)
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("FIELD_INVALID");

            verify(useCase, never()).request(any(), any(), any());
        }

        @Test
        @DisplayName("without an Idempotency-Key it is 400 FIELD_REQUIRED and never reaches the use case (accepted: P44)")
        void missingKeyIs400() {
            as("PATIENT").post().uri(URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
                            { "doctorId": "00000000-0000-7000-8000-000000000002", "startsAt": "2026-12-03T09:30:00Z" }
                            """)
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("FIELD_REQUIRED");

            verify(useCase, never()).request(any(), any(), any());
        }

        @Test
        @DisplayName("a doctor's token is 403 on a patient route and never reaches the use case (accepted: P20)")
        void doctorTokenIs403() {
            as("DOCTOR").post().uri(URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{}")
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");

            verify(useCase, never()).request(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("GET")
    class ListOwn {

        @Test
        @DisplayName("answers one page with meta.pagination")
        void page() {
            when(useCase.listOwn(any(Caller.class), eq(AppointmentStatus.CONFIRMED), eq(1), eq(5)))
                    .thenReturn(Mono.just(new AppointmentPageDto(List.of(response(AppointmentStatus.CONFIRMED)), 6)));

            as("PATIENT").get().uri(URI + "?status=CONFIRMED&page=1&size=5")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data.length()").isEqualTo(1)
                    .jsonPath("$.meta.pagination.totalElements").isEqualTo(6)
                    .jsonPath("$.meta.pagination.totalPages").isEqualTo(2);
        }

        @Test
        @DisplayName("an unknown status is 400, not 500")
        void unknownStatusIs400() {
            as("PATIENT").get().uri(URI + "?status=MAYBE")
                    .exchange()
                    .expectStatus().isBadRequest();

            verify(useCase, never()).listOwn(any(), any(), any(Integer.class), any(Integer.class));
        }
    }

    @Nested
    @DisplayName("POST /{id}/cancel")
    class Cancel {

        @Test
        @DisplayName("the use case's 409 keeps its code")
        void conflictKeepsCode() {
            when(useCase.cancelOwn(any(Caller.class), eq(ID)))
                    .thenReturn(Mono.error(new AppException(ErrorCode.APPOINTMENT_STATUS_CONFLICT)));

            as("PATIENT").post().uri(URI + "/" + ID + "/cancel")
                    .exchange()
                    .expectStatus().isEqualTo(409)
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("APPOINTMENT_STATUS_CONFLICT");
        }
    }
}
