package com.elioo.appointment.appointment.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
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
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerWebConfig;
import com.elioo.appointment.core.security.SecurityConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/** HTTP binding with the real security chain and error handler; the use case is mocked (GUIDE §6, §11). */
@WebMvcTest(controllers = DoctorAppointmentController.class,
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class})
@DisplayName("DoctorAppointmentController")
class DoctorAppointmentControllerTest {

    private static final String URI = "/api/v1/appointment/doctor/appointments";
    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final Caller DOCTOR = new Caller("user-d", Set.of("DOCTOR"));

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private AppointmentUseCase useCase;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    private static RequestPostProcessor as(String role) {
        return jwt().jwt(token -> token.subject("user-d")).authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    @Test
    @DisplayName("POST /{id}/accept answers 200 with the CONFIRMED appointment, for the token's doctor")
    void accepts() {
        when(useCase.accept(eq(DOCTOR), eq(ID))).thenReturn(new AppointmentResponseDto(ID, null, null,
                Instant.parse("2026-12-03T09:30:00Z"), null, AppointmentStatus.CONFIRMED, null, null));

        MvcTestResult result = mvc.post().uri(URI + "/" + ID + "/accept").with(as("DOCTOR")).exchange();

        assertThat(result).hasStatus(HttpStatus.OK);
        assertThat(result).bodyJson().extractingPath("$.data.status").isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("POST /{id}/decline keeps the use case's APPOINTMENT_NOT_FOUND")
    void declineNotFound() {
        when(useCase.decline(eq(DOCTOR), eq(ID))).thenThrow(new AppException(ErrorCode.APPOINTMENT_NOT_FOUND));

        MvcTestResult result = mvc.post().uri(URI + "/" + ID + "/decline").with(as("DOCTOR")).exchange();

        assertThat(result).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("APPOINTMENT_NOT_FOUND");
    }

    @Test
    @DisplayName("a patient's token is 403 on a doctor route and never reaches the use case (accepted: P20)")
    void patientTokenIs403() {
        MvcTestResult result = mvc.post().uri(URI + "/" + ID + "/accept").with(as("PATIENT")).exchange();

        assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
        verify(useCase, never()).accept(any(), any());
    }

    @Test
    @DisplayName("a page size over 100 is 400 and never reaches the use case")
    void pageTooLargeIs400() {
        MvcTestResult result = mvc.get().uri(URI + "?size=101").with(as("DOCTOR")).exchange();

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
        verify(useCase, never()).listForDoctor(any(), any(), any());
    }
}
