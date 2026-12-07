package com.elioo.appointment.appointment.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.elioo.appointment.appointment.application.port.in.AppointmentUseCase;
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

/** HTTP binding with the real security chain and error handler; the use case is mocked (GUIDE §6, §11). */
@WebMvcTest(controllers = PatientAppointmentController.class,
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
    private MockMvcTester mvc;

    @MockitoBean
    private AppointmentUseCase useCase;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    private static RequestPostProcessor as(String role) {
        return jwt().jwt(token -> token.subject("user-p")).authorities(new SimpleGrantedAuthority("ROLE_" + role));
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
                    .thenReturn(response(AppointmentStatus.REQUESTED));

            MvcTestResult result = mvc.post().uri(URI).with(as("PATIENT"))
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            { "doctorId": "00000000-0000-7000-8000-000000000002", "startsAt": "2026-12-03T09:30:00Z" }
                            """)
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.CREATED);
            assertThat(result).bodyJson()
                    .hasPathSatisfying("$.success", value -> assertThat(value).isEqualTo(true))
                    .hasPathSatisfying("$.data.status", value -> assertThat(value).isEqualTo("REQUESTED"));
        }

        @Test
        @DisplayName("a body without a doctor is 400 FIELD_INVALID and never reaches the use case")
        void missingDoctorIs400() {
            MvcTestResult result = mvc.post().uri(URI).with(as("PATIENT"))
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            { "startsAt": "2026-12-03T09:30:00Z" }
                            """)
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("FIELD_INVALID");
            verify(useCase, never()).request(any(), any(), any());
        }

        @Test
        @DisplayName("without an Idempotency-Key it is 400 FIELD_REQUIRED and never reaches the use case (accepted: P44)")
        void missingKeyIs400() {
            MvcTestResult result = mvc.post().uri(URI).with(as("PATIENT"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            { "doctorId": "00000000-0000-7000-8000-000000000002", "startsAt": "2026-12-03T09:30:00Z" }
                            """)
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("FIELD_REQUIRED");
            verify(useCase, never()).request(any(), any(), any());
        }

        @Test
        @DisplayName("a doctor's token is 403 on a patient route and never reaches the use case (accepted: P20)")
        void doctorTokenIs403() {
            MvcTestResult result = mvc.post().uri(URI).with(as("DOCTOR"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
            verify(useCase, never()).request(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("GET")
    class ListOwn {

        @Test
        @DisplayName("answers one page with meta.pagination, for the query's page and size")
        void page() {
            when(useCase.listOwn(any(Caller.class), eq(AppointmentStatus.CONFIRMED), any(Pageable.class))).thenAnswer(call ->
                    new PageImpl<>(List.of(response(AppointmentStatus.CONFIRMED)), call.getArgument(2), 6));

            MvcTestResult result = mvc.get().uri(URI + "?status=CONFIRMED&page=1&size=5").with(as("PATIENT")).exchange();

            assertThat(result).hasStatus(HttpStatus.OK);
            assertThat(result).bodyJson()
                    .hasPathSatisfying("$.data.length()", value -> assertThat(value).isEqualTo(1))
                    .hasPathSatisfying("$.meta.pagination.totalElements", value -> assertThat(value).isEqualTo(6))
                    .hasPathSatisfying("$.meta.pagination.totalPages", value -> assertThat(value).isEqualTo(2));
            ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
            verify(useCase).listOwn(any(Caller.class), eq(AppointmentStatus.CONFIRMED), pageable.capture());
            assertThat(pageable.getValue().getPageNumber()).isEqualTo(1);
            assertThat(pageable.getValue().getPageSize()).isEqualTo(5);
        }

        @Test
        @DisplayName("an unknown status is 400, not 500")
        void unknownStatusIs400() {
            MvcTestResult result = mvc.get().uri(URI + "?status=MAYBE").with(as("PATIENT")).exchange();

            assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
            verify(useCase, never()).listOwn(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("POST /{id}/cancel")
    class Cancel {

        @Test
        @DisplayName("the use case's 409 keeps its code")
        void conflictKeepsCode() {
            when(useCase.cancelOwn(any(Caller.class), eq(ID)))
                    .thenThrow(new AppException(ErrorCode.APPOINTMENT_STATUS_CONFLICT));

            MvcTestResult result = mvc.post().uri(URI + "/" + ID + "/cancel").with(as("PATIENT")).exchange();

            assertThat(result).hasStatus(HttpStatus.CONFLICT);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("APPOINTMENT_STATUS_CONFLICT");
        }
    }
}
