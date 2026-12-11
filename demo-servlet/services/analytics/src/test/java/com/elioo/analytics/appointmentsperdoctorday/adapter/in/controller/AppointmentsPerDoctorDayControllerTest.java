package com.elioo.analytics.appointmentsperdoctorday.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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

/**
 * HTTP binding with the real security chain and error handler (GUIDE §6, §11): the caller comes from a mock JWT,
 * the use case is mocked. The two routes, the query parameters, and which role may use which.
 */
@WebMvcTest(controllers = AppointmentsPerDoctorDayController.class,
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
    private MockMvcTester mvc;

    @MockitoBean
    private AppointmentsPerDoctorDayUseCase useCase;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    private static RequestPostProcessor as(String role) {
        return jwt().jwt(token -> token.subject("user-a")).authorities(new SimpleGrantedAuthority("ROLE_" + role));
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
            when(useCase.forViewer(any(Caller.class), any(ReportRange.class), eq(DOCTOR_ID))).thenReturn(rows(null));

            MvcTestResult result = mvc.get()
                    .uri(VIEWER_URI + "?from=2026-12-01&to=2026-12-31&doctorId=" + DOCTOR_ID)
                    .with(as("ANALYTICS-VIEWER")).exchange();

            assertThat(result).hasStatus(HttpStatus.OK);
            assertThat(result).bodyJson()
                    .hasPathSatisfying("$.success", value -> assertThat(value).isEqualTo(true))
                    .hasPathSatisfying("$.data[0].day", value -> assertThat(value).isEqualTo("2026-12-10"))
                    .hasPathSatisfying("$.data[0].doctorId", value -> assertThat(value).isEqualTo(DOCTOR_ID.toString()))
                    .hasPathSatisfying("$.data[0].appointments", value -> assertThat(value).isEqualTo(2))
                    .doesNotHavePath("$.data[0].tenantId")
                    .hasPathSatisfying("$.meta.pagination.totalElements", value -> assertThat(value).isEqualTo(1));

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
            when(useCase.forViewer(any(), any(), isNull())).thenReturn(List.of());

            MvcTestResult result = mvc.get().uri(VIEWER_URI + "?from=2026-12-01&to=2026-12-31")
                    .with(as("ANALYTICS-VIEWER")).exchange();

            assertThat(result).hasStatus(HttpStatus.OK);
            assertThat(result).bodyJson()
                    .hasPathSatisfying("$.meta.pagination.totalElements", value -> assertThat(value).isEqualTo(0));
        }

        @Test
        @DisplayName("a from after the to is 400 FIELD_INVALID and never reaches the use case")
        void fromAfterToIs400() {
            MvcTestResult result = mvc.get().uri(VIEWER_URI + "?from=2026-12-31&to=2026-12-01")
                    .with(as("ANALYTICS-VIEWER")).exchange();

            assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("FIELD_INVALID");
            verify(useCase, never()).forViewer(any(), any(), any());
        }

        @Test
        @DisplayName("a missing or unreadable date is 400 REQUEST_INVALID")
        void unreadableDateIs400() {
            MvcTestResult missing = mvc.get().uri(VIEWER_URI + "?from=2026-12-01").with(as("ANALYTICS-VIEWER")).exchange();
            MvcTestResult unreadable = mvc.get().uri(VIEWER_URI + "?from=tomorrow&to=2026-12-01")
                    .with(as("ANALYTICS-VIEWER")).exchange();

            assertThat(missing).hasStatus(HttpStatus.BAD_REQUEST);
            assertThat(missing).bodyJson().extractingPath("$.error.code").isEqualTo("REQUEST_INVALID");
            assertThat(unreadable).hasStatus(HttpStatus.BAD_REQUEST);
            assertThat(unreadable).bodyJson().extractingPath("$.error.code").isEqualTo("REQUEST_INVALID");
        }

        @Test
        @DisplayName("the use case's AppException keeps its code")
        void propagatesError() {
            when(useCase.forViewer(any(), any(), any())).thenThrow(new AppException(ErrorCode.AUTH_FORBIDDEN));

            MvcTestResult result = mvc.get().uri(VIEWER_URI + "?from=2026-12-01&to=2026-12-31")
                    .with(as("ANALYTICS-VIEWER")).exchange();

            assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
        }

        @Test
        @DisplayName("an admin token is not a viewer token: 403")
        void adminRoleCannotUseTheViewerRoute() {
            MvcTestResult result = mvc.get().uri(VIEWER_URI + "?from=2026-12-01&to=2026-12-31")
                    .with(as("ANALYTICS-ADMIN")).exchange();

            assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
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
                    .thenReturn(rows("acme"));

            MvcTestResult result = mvc.get()
                    .uri(ADMIN_URI + "?from=2026-12-01&to=2026-12-31&doctorId=" + DOCTOR_ID + "&tenantId=acme")
                    .with(as("ANALYTICS-ADMIN")).exchange();

            assertThat(result).hasStatus(HttpStatus.OK);
            assertThat(result).bodyJson()
                    .hasPathSatisfying("$.data[0].tenantId", value -> assertThat(value).isEqualTo("acme"))
                    .hasPathSatisfying("$.meta.pagination.totalElements", value -> assertThat(value).isEqualTo(1));
        }

        @Test
        @DisplayName("the tenantId and the doctor are optional")
        void optionalParameters() {
            when(useCase.forAdmin(any(), any(), isNull(), isNull())).thenReturn(rows(null));

            MvcTestResult result = mvc.get().uri(ADMIN_URI + "?from=2026-12-01&to=2026-12-31")
                    .with(as("ANALYTICS-ADMIN")).exchange();

            assertThat(result).hasStatus(HttpStatus.OK);
        }

        @Test
        @DisplayName("a viewer token is not an admin token: 403")
        void viewerRoleCannotUseTheAdminRoute() {
            MvcTestResult result = mvc.get().uri(ADMIN_URI + "?from=2026-12-01&to=2026-12-31")
                    .with(as("ANALYTICS-VIEWER")).exchange();

            assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
            verify(useCase, never()).forAdmin(any(), any(), any(), any());
        }
    }
}
