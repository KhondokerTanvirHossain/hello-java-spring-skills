package com.elioo.analytics.integration.appointmentsperdoctorday;

import java.sql.SQLException;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RefreshReportUseCase;
import com.elioo.analytics.integration.security.TestJwts;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The report's two routes against real Postgres (P52): the roles, the range rule, and a database that is down.
 */
@DisplayName("Appointments per doctor and day: the API")
class AppointmentsPerDoctorDayApiIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final String VIEWER_URI = "/api/v1/analytics/analytics-viewer/appointments-per-doctor-day";
    private static final String RANGE = "?from=2026-12-01&to=2026-12-31";

    @Autowired
    private RefreshReportUseCase refresh;

    @Autowired
    private DataSource dataSource;

    @Test
    @DisplayName("a viewer reads the report, and the rows carry no tenantId")
    void viewerReadsTheReport() {
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        refresh.refresh();

        restTestClient.get().uri(VIEWER_URI + RANGE + "&doctorId=" + DOCTOR_A)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("viewer-1", "ANALYTICS-VIEWER")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.success").isEqualTo(true)
                .jsonPath("$.data[0].day").isEqualTo("2026-12-10")
                .jsonPath("$.data[0].doctorId").isEqualTo(DOCTOR_A.toString())
                .jsonPath("$.data[0].appointments").isEqualTo(1)
                .jsonPath("$.data[0].tenantId").doesNotExist()
                .jsonPath("$.data[1]").doesNotExist();
    }

    @Test
    @DisplayName("an admin reads the same report, and another doctor's filter leaves it out")
    void adminReadsAndFilters() {
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
        refresh.refresh();
        String adminUri = VIEWER_URI.replace("analytics-viewer", "analytics-admin");

        restTestClient.get().uri(adminUri + RANGE)
                .headers(headers -> headers.setBearerAuth(TestJwts.untenanted("admin-1", "ANALYTICS-ADMIN")))
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.data[0].appointments").isEqualTo(1);
        restTestClient.get().uri(adminUri + RANGE + "&doctorId=" + DOCTOR_B)
                .headers(headers -> headers.setBearerAuth(TestJwts.untenanted("admin-1", "ANALYTICS-ADMIN")))
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.data[0]").doesNotExist();
    }

    @Test
    @DisplayName("a patient token is 403 AUTH_FORBIDDEN")
    void patientRoleIsForbidden() {
        restTestClient.get().uri(VIEWER_URI + RANGE)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("patient-1", "PATIENT")))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
    }

    @Test
    @DisplayName("a from after the to is 400 FIELD_INVALID")
    void fromAfterToIs400() {
        restTestClient.get().uri(VIEWER_URI + "?from=2026-12-31&to=2026-12-01")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("viewer-1", "ANALYTICS-VIEWER")))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error.code").isEqualTo("FIELD_INVALID");
    }

    @Test
    @DisplayName("with the analytics database down the route answers 503 DOWNSTREAM_UNAVAILABLE")
    void analyticsDatabaseDownAnswers503() throws SQLException {
        String container = POSTGRES.getContainerId();
        POSTGRES.getDockerClient().pauseContainerCmd(container).exec();
        try {
            // A pooled connection used a moment ago is handed out without a liveness check: drop the idle ones, so the
            // request has to open a new connection, which the paused server never answers.
            dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().softEvictConnections();
            restTestClient.get().uri(VIEWER_URI + RANGE)
                    .headers(headers -> headers.setBearerAuth(TestJwts.token("viewer-1", "ANALYTICS-VIEWER")))
                    .exchange()
                    .expectStatus().isEqualTo(503)
                    .expectBody().jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
        } finally {
            POSTGRES.getDockerClient().unpauseContainerCmd(container).exec();
        }
    }
}
