package com.elioo.appointment.patient.adapter.in.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockJwt;

import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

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

import reactor.core.publisher.Mono;

/** HTTP binding with the real security chain and error handler; the use case is mocked (GUIDE §6, §11). */
@WebFluxTest(controllers = PatientController.class,
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class})
@DisplayName("PatientController")
class PatientControllerTest {

    private static final String URI = "/api/v1/appointment/patient/me";

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    private PatientUseCase useCase;

    @MockitoBean
    private ReactiveJwtDecoder jwtDecoder;

    private WebTestClient asPatient() {
        return webTestClient.mutateWith(mockJwt().jwt(jwt -> jwt.subject("user-p"))
                .authorities(new SimpleGrantedAuthority("ROLE_PATIENT")));
    }

    @Test
    @DisplayName("POST answers 201 with the profile")
    void registers() {
        when(useCase.register(any(Caller.class), any())).thenReturn(Mono.just(new PatientResponseDto(
                UUID.fromString("00000000-0000-7000-8000-000000000001"), "Rahim", LocalDate.parse("1990-04-12"), null, null)));

        asPatient().post().uri(URI)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "fullName": "Rahim", "dateOfBirth": "1990-04-12" }
                        """)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.fullName").isEqualTo("Rahim");
    }

    @Test
    @DisplayName("POST with a blank name is 400 FIELD_INVALID and the error echoes no value")
    void blankNameIs400() {
        asPatient().post().uri(URI)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "fullName": " ", "dateOfBirth": "1990-04-12" }
                        """)
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID");

        verify(useCase, never()).register(any(), any());
    }

    @Test
    @DisplayName("GET keeps the use case's PATIENT_NOT_FOUND")
    void notFound() {
        when(useCase.getOwn(any(Caller.class))).thenReturn(Mono.error(new AppException(ErrorCode.PATIENT_NOT_FOUND)));

        asPatient().get().uri(URI)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("PATIENT_NOT_FOUND");
    }

    @Test
    @DisplayName("DELETE answers 200 in the envelope")
    void deletes() {
        when(useCase.deleteOwn(eq(new Caller("user-p", Set.of("PATIENT"))))).thenReturn(Mono.empty());

        asPatient().delete().uri(URI)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.success").isEqualTo(true);
    }
}
