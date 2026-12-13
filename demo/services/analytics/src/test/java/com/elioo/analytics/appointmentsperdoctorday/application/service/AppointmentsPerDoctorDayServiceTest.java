package com.elioo.analytics.appointmentsperdoctorday.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.dto.response.AppointmentsPerDoctorDayResponseDto;
import com.elioo.analytics.appointmentsperdoctorday.application.port.out.AppointmentsPerDoctorDayPersistencePort;
import com.elioo.analytics.appointmentsperdoctorday.domain.AppointmentsPerDoctorDay;
import com.elioo.analytics.appointmentsperdoctorday.domain.ReportRange;
import com.elioo.analytics.core.security.Caller;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.validation.ErrorCode;

import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

/**
 * Which rows a caller may read (P52, R11): the scope the service hands the port, with tenancy off and on. The
 * port is mocked; the SQL and the row-level security are the integration tests'.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AppointmentsPerDoctorDayService")
class AppointmentsPerDoctorDayServiceTest {

    private static final ReportRange RANGE = ReportRange.of(LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-31"));
    private static final UUID DOCTOR_A = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    private static final UUID DOCTOR_B = UUID.fromString("00000000-0000-7000-8000-00000000000b");
    private static final LocalDate DAY_1 = LocalDate.parse("2026-12-10");
    private static final LocalDate DAY_2 = LocalDate.parse("2026-12-11");

    private static final Caller VIEWER = new Caller("viewer-1", Set.of("ANALYTICS-VIEWER"));
    private static final Caller ADMIN = new Caller("admin-1", Set.of("ANALYTICS-ADMIN"));
    private static final Caller TENANT_VIEWER = new Caller("viewer-2", Set.of("ANALYTICS-VIEWER"), "north-east");
    private static final Caller TENANT_ADMIN = new Caller("admin-2", Set.of("ANALYTICS-ADMIN"), "north-east");

    @Mock
    private AppointmentsPerDoctorDayPersistencePort port;

    private AppointmentsPerDoctorDayService service(boolean tenancy) {
        return new AppointmentsPerDoctorDayService(port, tenancy);
    }

    private static AppointmentsPerDoctorDay row(String tenant, LocalDate day, UUID doctor, int appointments) {
        return new AppointmentsPerDoctorDay(tenant, day, doctor, appointments);
    }

    @Nested
    @DisplayName("without tenancy")
    class WithoutTenancy {

        @Test
        @DisplayName("a viewer reads with no scope, and no tenantId in the rows")
        void viewerHasNoScope() {
            when(port.find(isNull(), any(), any())).thenReturn(Flux.just(row(null, DAY_1, DOCTOR_A, 2)));

            StepVerifier.create(service(false).forViewer(VIEWER, RANGE, null))
                    .assertNext(rows -> assertThat(rows).containsExactly(
                            new AppointmentsPerDoctorDayResponseDto(DAY_1, DOCTOR_A, 2, null)))
                    .verifyComplete();

            verify(port).find(null, RANGE, null);
        }

        @Test
        @DisplayName("an admin reads with no scope, and a tenantId it sends is not a scope")
        void adminHasNoScope() {
            when(port.find(isNull(), any(), any())).thenReturn(Flux.just(row(null, DAY_1, DOCTOR_A, 1)));

            StepVerifier.create(service(false).forAdmin(ADMIN, RANGE, DOCTOR_A, "acme"))
                    .assertNext(rows -> assertThat(rows).hasSize(1))
                    .verifyComplete();

            verify(port).find(null, RANGE, DOCTOR_A);
        }
    }

    @Nested
    @DisplayName("with tenancy")
    class WithTenancy {

        @Test
        @DisplayName("a viewer reads its own tenant, and the rows carry no tenantId")
        void viewerScopeIsItsTenant() {
            when(port.find(any(), any(), any())).thenReturn(Flux.just(row("north-east", DAY_1, DOCTOR_A, 3)));

            StepVerifier.create(service(true).forViewer(TENANT_VIEWER, RANGE, DOCTOR_A))
                    .assertNext(rows -> assertThat(rows).containsExactly(
                            new AppointmentsPerDoctorDayResponseDto(DAY_1, DOCTOR_A, 3, null)))
                    .verifyComplete();

            verify(port).find("north-east", RANGE, DOCTOR_A);
        }

        @Test
        @DisplayName("a viewer with no tenant is AUTH_FORBIDDEN, and nothing is read")
        void viewerWithoutTenantIsForbidden() {
            StepVerifier.create(service(true).forViewer(VIEWER, RANGE, null))
                    .expectErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(AppException.class,
                            a -> assertThat(a.getErrorCode()).isEqualTo(ErrorCode.AUTH_FORBIDDEN)))
                    .verify();

            verifyNoInteractions(port);
        }

        @Test
        @DisplayName("an admin with no tenantId reads every tenant, and the rows name theirs")
        void adminWithoutTenantIdReadsAll() {
            when(port.find(any(), any(), any())).thenReturn(Flux.just(
                    row("acme", DAY_1, DOCTOR_A, 1), row("north-east", DAY_1, DOCTOR_A, 2)));

            StepVerifier.create(service(true).forAdmin(ADMIN, RANGE, null, null))
                    .assertNext(rows -> assertThat(rows).extracting(AppointmentsPerDoctorDayResponseDto::tenantId)
                            .containsExactly("acme", "north-east"))
                    .verifyComplete();

            verify(port).find("*", RANGE, null);
        }

        @Test
        @DisplayName("an admin with a tenantId reads that tenant")
        void adminWithTenantIdReadsOne() {
            when(port.find(any(), any(), any())).thenReturn(Flux.just(row("acme", DAY_1, DOCTOR_B, 4)));

            StepVerifier.create(service(true).forAdmin(ADMIN, RANGE, null, "acme"))
                    .assertNext(rows -> assertThat(rows).containsExactly(
                            new AppointmentsPerDoctorDayResponseDto(DAY_1, DOCTOR_B, 4, "acme")))
                    .verifyComplete();

            verify(port).find("acme", RANGE, null);
        }

        @Test
        @DisplayName("an admin whose token carries a tenant is AUTH_FORBIDDEN on the platform route, and nothing is read")
        void adminWithATenantIsRefused() {
            for (String asked : new String[] {null, "acme", "north-east"}) {
                StepVerifier.create(service(true).forAdmin(TENANT_ADMIN, RANGE, null, asked))
                        .expectErrorSatisfies(e -> assertThat(e).as("tenantId '%s'", asked)
                                .isInstanceOfSatisfying(AppException.class,
                                        a -> assertThat(a.getErrorCode()).isEqualTo(ErrorCode.AUTH_FORBIDDEN)))
                        .verify();
            }

            verifyNoInteractions(port);
        }

        @Test
        @DisplayName("a tenantId that is no slug, the all-tenants marker included, is FIELD_INVALID and nothing is read")
        void adminTenantIdMustBeASlug() {
            for (String bad : List.of("*", "Acme", "a", "north east", "")) {
                StepVerifier.create(service(true).forAdmin(ADMIN, RANGE, null, bad))
                        .expectErrorSatisfies(e -> assertThat(e).as("tenantId '%s'", bad)
                                .isInstanceOfSatisfying(AppException.class,
                                        a -> assertThat(a.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID)))
                        .verify();
            }

            verify(port, never()).find(anyString(), any(), any());
        }
    }

    @Test
    @DisplayName("rows come back ordered by day, then doctor, whatever order the port answers in")
    void ordersByDayThenDoctor() {
        when(port.find(isNull(), any(), any())).thenReturn(Flux.just(
                row(null, DAY_2, DOCTOR_A, 1), row(null, DAY_1, DOCTOR_B, 1), row(null, DAY_1, DOCTOR_A, 1)));

        StepVerifier.create(service(false).forViewer(VIEWER, RANGE, null))
                .assertNext(rows -> assertThat(rows).extracting(AppointmentsPerDoctorDayResponseDto::day,
                                AppointmentsPerDoctorDayResponseDto::doctorId)
                        .containsExactly(
                                tuple(DAY_1, DOCTOR_A),
                                tuple(DAY_1, DOCTOR_B),
                                tuple(DAY_2, DOCTOR_A)))
                .verifyComplete();
    }

    @Test
    @DisplayName("a port error passes through unchanged")
    void portErrorPassesThrough() {
        when(port.find(isNull(), any(), any())).thenReturn(Flux.error(new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE)));

        StepVerifier.create(service(false).forViewer(VIEWER, RANGE, null))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                        .isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE))
                .verify();
    }
}
