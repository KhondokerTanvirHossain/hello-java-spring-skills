package com.elioo.appointment.patient.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.elioo.appointment.core.adapter.in.web.GlobalExceptionHandler;
import com.elioo.appointment.core.config.ClockConfig;
import com.elioo.appointment.core.config.LoggingConfig;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerWebConfig;
import com.elioo.appointment.core.security.SecurityConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.patient.application.port.in.PatientUseCase;
import com.elioo.appointment.patient.application.port.in.dto.response.PatientResponseDto;

/** HTTP binding with the real security chain and error handler; the use case is mocked (GUIDE §6, §11). */
@WebMvcTest(controllers = PatientController.class,
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class})
@DisplayName("PatientController")
class PatientControllerTest {

    private static final String URI = "/api/v1/appointment/patient/me";

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private PatientUseCase useCase;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    private static RequestPostProcessor asPatient() {
        return jwt().jwt(token -> token.subject("user-p")).authorities(new SimpleGrantedAuthority("ROLE_PATIENT"));
    }

    @Test
    @DisplayName("POST answers 201 with the profile")
    void registers() {
        when(useCase.register(any(Caller.class), any())).thenReturn(new PatientResponseDto(
                UUID.fromString("00000000-0000-7000-8000-000000000001"), "Rahim", LocalDate.parse("1990-04-12"), null, null));

        MvcTestResult result = mvc.post().uri(URI).with(asPatient())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        { "fullName": "Rahim", "dateOfBirth": "1990-04-12" }
                        """)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.CREATED);
        assertThat(result).bodyJson().extractingPath("$.data.fullName").isEqualTo("Rahim");
    }

    @Test
    @DisplayName("POST with a blank name is 400 FIELD_INVALID and the error echoes no value")
    void blankNameIs400() {
        MvcTestResult result = mvc.post().uri(URI).with(asPatient())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        { "fullName": " ", "dateOfBirth": "1990-04-12" }
                        """)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("FIELD_INVALID");
        assertThat(result).bodyText().doesNotContain("1990-04-12");
        verify(useCase, never()).register(any(), any());
    }

    @Test
    @DisplayName("GET keeps the use case's PATIENT_NOT_FOUND")
    void notFound() {
        when(useCase.getOwn(any(Caller.class))).thenThrow(new AppException(ErrorCode.PATIENT_NOT_FOUND));

        MvcTestResult result = mvc.get().uri(URI).with(asPatient()).exchange();

        assertThat(result).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("PATIENT_NOT_FOUND");
    }

    @Test
    @DisplayName("DELETE answers 200 in the envelope, for the token's caller")
    void deletes() {
        MvcTestResult result = mvc.delete().uri(URI).with(asPatient()).exchange();

        assertThat(result).hasStatus(HttpStatus.OK);
        assertThat(result).bodyJson().extractingPath("$.success").isEqualTo(true);
        verify(useCase).deleteOwn(new Caller("user-p", Set.of("PATIENT")));
    }
}
