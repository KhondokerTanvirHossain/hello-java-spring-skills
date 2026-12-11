package com.elioo.analytics.appointmentsperdoctorday.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockJwt;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.AppointmentsPerDoctorDayUseCase;
import com.elioo.analytics.appointmentsperdoctorday.application.port.in.dto.response.AppointmentsPerDoctorDayResponseDto;
import com.elioo.analytics.appointmentsperdoctorday.domain.ReportRange;
import com.elioo.analytics.core.adapter.in.web.GlobalExceptionHandler;
import com.elioo.analytics.core.config.ClockConfig;
import com.elioo.analytics.core.config.LoggingConfig;
import com.elioo.analytics.core.idempotency.IdempotencyWebConfig;
import com.elioo.analytics.core.security.Caller;
import com.elioo.analytics.core.security.CallerWebConfig;
import com.elioo.analytics.core.security.SecurityConfig;
import com.elioo.analytics.core.security.SecurityErrorWriter;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.validation.ErrorCode;

import reactor.core.publisher.Mono;

/**
 * HTTP binding with the real security chain and error handler (GUIDE §6, §11): the caller comes from a mock JWT,
 * the use case is mocked. The two routes, the query parameters, and which role may use which.
 */
@WebFluxTest(controllers = AppointmentsPerDoctorDayController.class,
        properties = {
            "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test",
            "elioo.security.roles=analytics-viewer,analytics-admin"
        })
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class, IdempotencyWebConfig.class})
@DisplayName("AppointmentsPerDoctorDayController")
class AppointmentsPerDoctorDayControllerTest {

    private static final String VIEWER_URI = "/api/v1/analytics/analytics-viewer/appointments-per-doctor-day";
    private static final String ADMIN_URI = "/api/v1/analytics/analytics-admin/appointments-per-doctor-day";
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    private static final LocalDate DAY = LocalDate.parse("2026-12-10");

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    private AppointmentsPerDoctorDayUseCase useCase;

    @MockitoBean
    private ReactiveJwtDecoder jwtDecoder;

    private WebTestClient as(String role) {
        return webTestClient.mutateWith(mockJwt().jwt(jwt -> jwt.subject("user-a"))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static List<AppointmentsPerDoctorDayResponseDto> rows(String tenantId) {
        return List.of(new AppointmentsPerDoctorDayResponseDto(DAY, DOCTOR_ID, 2, tenantId));
    }

    @Nested
    @DisplayName("GET analytics-viewer")
    class Viewer {

        @Test
        @DisplayName("wraps the rows in a 200 envelope with a single-page meta, and binds the range and doctor")
        void returnsTheRows() {
            when(useCase.forViewer(any(Caller.class), any(ReportRange.class), eq(DOCTOR_ID))).thenReturn(Mono.just(rows(null)));

            as("ANALYTICS-VIEWER").get().uri(VIEWER_URI + "?from=2026-12-01&to=2026-12-31&doctorId=" + DOCTOR_ID)
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.success").isEqualTo(true)
                    .jsonPath("$.data[0].day").isEqualTo("2026-12-10")
                    .jsonPath("$.data[0].doctorId").isEqualTo(DOCTOR_ID.toString())
                    .jsonPath("$.data[0].appointments").isEqualTo(2)
                    .jsonPath("$.data[0].tenantId").doesNotExist()
                    .jsonPath("$.meta.pagination.totalElements").isEqualTo(1);

            ArgumentCaptor<ReportRange> range = ArgumentCaptor.forClass(ReportRange.class);
            ArgumentCaptor<Caller> caller = ArgumentCaptor.forClass(Caller.class);
            verify(useCase).forViewer(caller.capture(), range.capture(), eq(DOCTOR_ID));
            assertThat(range.getValue().from()).isEqualTo(LocalDate.parse("2026-12-01"));
            assertThat(range.getValue().to()).isEqualTo(LocalDate.parse("2026-12-31"));
            assertThat(caller.getValue().userId()).isEqualTo("user-a");
        }

        @Test
        @DisplayName("the doctor is optional")
        void doctorIsOptional() {
            when(useCase.forViewer(any(), any(), isNull())).thenReturn(Mono.just(List.of()));

            as("ANALYTICS-VIEWER").get().uri(VIEWER_URI + "?from=2026-12-01&to=2026-12-31")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.meta.pagination.totalElements").isEqualTo(0);
        }

        @Test
        @DisplayName("a from after the to is 400 FIELD_INVALID and never reaches the use case")
        void fromAfterToIs400() {
            as("ANALYTICS-VIEWER").get().uri(VIEWER_URI + "?from=2026-12-31&to=2026-12-01")
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.error.code").isEqualTo("FIELD_INVALID");

            verify(useCase, never()).forViewer(any(), any(), any());
        }

        @Test
        @DisplayName("a missing or unreadable date is 400 REQUEST_INVALID")
        void unreadableDateIs400() {
            as("ANALYTICS-VIEWER").get().uri(VIEWER_URI + "?from=2026-12-01")
                    .exchange().expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");
            as("ANALYTICS-VIEWER").get().uri(VIEWER_URI + "?from=tomorrow&to=2026-12-01")
                    .exchange().expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");
        }

        @Test
        @DisplayName("the use case's AppException keeps its code")
        void propagatesError() {
            when(useCase.forViewer(any(), any(), any())).thenReturn(Mono.error(new AppException(ErrorCode.AUTH_FORBIDDEN)));

            as("ANALYTICS-VIEWER").get().uri(VIEWER_URI + "?from=2026-12-01&to=2026-12-31")
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
        }

        @Test
        @DisplayName("an admin token is not a viewer token: 403")
        void adminRoleCannotUseTheViewerRoute() {
            as("ANALYTICS-ADMIN").get().uri(VIEWER_URI + "?from=2026-12-01&to=2026-12-31")
                    .exchange().expectStatus().isForbidden();

            verify(useCase, never()).forViewer(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("GET analytics-admin")
    class Admin {

        @Test
        @DisplayName("binds the tenantId beside the range and doctor, and the rows may name a tenant")
        void returnsTheRowsOfATenant() {
            when(useCase.forAdmin(any(Caller.class), any(ReportRange.class), eq(DOCTOR_ID), eq("acme")))
                    .thenReturn(Mono.just(rows("acme")));

            as("ANALYTICS-ADMIN").get().uri(ADMIN_URI + "?from=2026-12-01&to=2026-12-31&doctorId=" + DOCTOR_ID + "&tenantId=acme")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data[0].tenantId").isEqualTo("acme")
                    .jsonPath("$.meta.pagination.totalElements").isEqualTo(1);
        }

        @Test
        @DisplayName("the tenantId and the doctor are optional")
        void optionalParameters() {
            when(useCase.forAdmin(any(), any(), isNull(), isNull())).thenReturn(Mono.just(rows(null)));

            as("ANALYTICS-ADMIN").get().uri(ADMIN_URI + "?from=2026-12-01&to=2026-12-31")
                    .exchange().expectStatus().isOk();
        }

        @Test
        @DisplayName("a viewer token is not an admin token: 403")
        void viewerRoleCannotUseTheAdminRoute() {
            as("ANALYTICS-VIEWER").get().uri(ADMIN_URI + "?from=2026-12-01&to=2026-12-31")
                    .exchange().expectStatus().isForbidden();

            verify(useCase, never()).forAdmin(any(), any(), any(), any());
        }
    }
}
