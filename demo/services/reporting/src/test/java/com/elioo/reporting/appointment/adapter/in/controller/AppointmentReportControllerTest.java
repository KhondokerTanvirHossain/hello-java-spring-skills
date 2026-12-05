package com.elioo.reporting.appointment.adapter.in.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockJwt;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.reporting.appointment.application.port.in.AppointmentReportUseCase;
import com.elioo.reporting.appointment.application.port.in.dto.response.DailyCountResponseDto;
import com.elioo.reporting.core.adapter.in.web.GlobalExceptionHandler;
import com.elioo.reporting.core.config.ClockConfig;
import com.elioo.reporting.core.config.LoggingConfig;
import com.elioo.reporting.core.security.CallerWebConfig;
import com.elioo.reporting.core.security.SecurityConfig;
import com.elioo.reporting.core.security.SecurityErrorWriter;
import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.validation.ErrorCode;

import reactor.core.publisher.Mono;

/** HTTP binding with the real security chain and error handler; the use case is mocked (GUIDE §6, §11). */
@WebFluxTest(controllers = AppointmentReportController.class,
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class})
@DisplayName("AppointmentReportController")
class AppointmentReportControllerTest {

    private static final String URI = "/api/v1/reporting/admin/appointments/daily-counts";
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final LocalDate FROM = LocalDate.parse("2026-12-01");
    private static final LocalDate TO = LocalDate.parse("2026-12-07");

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    private AppointmentReportUseCase useCase;

    @MockitoBean
    private ReactiveJwtDecoder jwtDecoder;

    private WebTestClient as(String role) {
        return webTestClient.mutateWith(mockJwt().jwt(jwt -> jwt.subject("user-x"))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @Test
    @DisplayName("GET answers 200 with the use case's counts, the days read as ISO dates")
    void answersTheCounts() {
        when(useCase.dailyCounts(FROM, TO)).thenReturn(Mono.just(List.of(new DailyCountResponseDto(DOCTOR_ID, FROM, 3))));

        as("ADMIN").get().uri(URI + "?from=2026-12-01&to=2026-12-07")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data[0].doctorId").isEqualTo(DOCTOR_ID.toString())
                .jsonPath("$.data[0].day").isEqualTo("2026-12-01")
                .jsonPath("$.data[0].count").isEqualTo(3);
    }

    @Test
    @DisplayName("keeps the use case's FIELD_INVALID as 400")
    void keepsFieldInvalid() {
        when(useCase.dailyCounts(FROM, TO)).thenReturn(Mono.error(new AppException(ErrorCode.FIELD_INVALID)));

        as("ADMIN").get().uri(URI + "?from=2026-12-01&to=2026-12-07")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID");
    }

    @Test
    @DisplayName("a missing to is 400 and never reaches the use case")
    void missingToIs400() {
        as("ADMIN").get().uri(URI + "?from=2026-12-01")
                .exchange()
                .expectStatus().isBadRequest();

        verify(useCase, never()).dailyCounts(any(), any());
    }

    @Test
    @DisplayName("a patient's token is 403 on an admin route and never reaches the use case (accepted: P20)")
    void patientTokenIs403() {
        as("PATIENT").get().uri(URI + "?from=2026-12-01&to=2026-12-07")
                .exchange()
                .expectStatus().isForbidden();

        verify(useCase, never()).dailyCounts(any(), any());
    }

    @Test
    @DisplayName("no token is 401")
    void noTokenIs401() {
        webTestClient.get().uri(URI + "?from=2026-12-01&to=2026-12-07")
                .exchange()
                .expectStatus().isUnauthorized();

        verify(useCase, never()).dailyCounts(any(), any());
    }
}
