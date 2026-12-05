package com.elioo.reporting.integration.appointment;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.client.RestTestClient;

import com.elioo.reporting.core.util.Ids;
import com.elioo.reporting.integration.AbstractIntegrationTest;
import com.elioo.reporting.integration.security.TestJwts;

/**
 * The daily counts end to end against real Postgres (GUIDE §11, §16): the report reads the copy as the
 * listener leaves it, so each test writes its rows into reporting.appointment_view directly; the
 * listener's own test proves the copy follows the topic. Admin only (accepted: P20).
 */
@DisplayName("Appointment report API against real Postgres")
class AppointmentReportApiIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = "/api/v1/reporting/admin/appointments/daily-counts";
    // Postgres orders uuids by their bytes: A before B.
    private static final UUID DOCTOR_A = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    private static final UUID DOCTOR_B = UUID.fromString("00000000-0000-7000-8000-00000000000b");
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");

    private void copy(UUID doctorId, String startsAt, String status) {
        jdbcClient.sql("""
                        INSERT INTO reporting.appointment_view (id, doctor_id, patient_id, starts_at, status, source_version)
                        VALUES (:id, :doctorId, :patientId, :startsAt, :status, 1)
                        """)
                .param("id", Ids.newId())
                .param("doctorId", doctorId)
                .param("patientId", PATIENT_ID)
                .param("startsAt", OffsetDateTime.ofInstant(Instant.parse(startsAt), ZoneOffset.UTC))
                .param("status", status)
                .update();
    }

    private RestTestClient.ResponseSpec report(String from, String to, String token) {
        return restTestClient.get().uri(URI + "?from=" + from + "&to=" + to)
                .headers(headers -> {
                    if (token != null) {
                        headers.setBearerAuth(token);
                    }
                })
                .exchange();
    }

    private static String admin() {
        return TestJwts.token("admin-a", "ADMIN");
    }

    @BeforeEach
    void givenCopies() {
        copy(DOCTOR_A, "2026-12-01T00:00:00Z", "REQUESTED");      // the first instant of Dec 1 (UTC)
        copy(DOCTOR_A, "2026-12-01T23:59:59Z", "CONFIRMED");      // the last second of Dec 1
        copy(DOCTOR_A, "2026-12-01T12:00:00Z", "CANCELLED");      // not counted
        copy(DOCTOR_A, "2026-12-01T13:00:00Z", "DECLINED");       // not counted
        copy(DOCTOR_B, "2026-12-01T10:00:00Z", "REQUESTED");
        copy(DOCTOR_A, "2026-12-02T23:59:59Z", "REQUESTED");      // the last second of Dec 2, the range's end
        copy(DOCTOR_A, "2026-11-30T23:59:59Z", "REQUESTED");      // before the range
        copy(DOCTOR_B, "2026-12-03T00:00:00Z", "CONFIRMED");      // after the range
        jdbcClient.sql("""
                        INSERT INTO reporting.appointment_view (id, source_version, deleted)
                        VALUES (:id, 2, true)
                        """)
                .param("id", Ids.newId())
                .update();                                       // a deleted copy, never counted
    }

    @Test
    @DisplayName("counts the live REQUESTED and CONFIRMED copies per doctor per UTC day, from..to inclusive, by day then doctor")
    void countsPerDoctorPerDay() {
        report("2026-12-01", "2026-12-02", admin())
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.length()").isEqualTo(3)
                .jsonPath("$.data[0].doctorId").isEqualTo(DOCTOR_A.toString())
                .jsonPath("$.data[0].day").isEqualTo("2026-12-01")
                .jsonPath("$.data[0].count").isEqualTo(2)
                .jsonPath("$.data[1].doctorId").isEqualTo(DOCTOR_B.toString())
                .jsonPath("$.data[1].day").isEqualTo("2026-12-01")
                .jsonPath("$.data[1].count").isEqualTo(1)
                .jsonPath("$.data[2].doctorId").isEqualTo(DOCTOR_A.toString())
                .jsonPath("$.data[2].day").isEqualTo("2026-12-02")
                .jsonPath("$.data[2].count").isEqualTo(1);
    }

    @Test
    @DisplayName("a patient's token is 403: the report is admin only")
    void patientTokenIs403() {
        report("2026-12-01", "2026-12-02", TestJwts.token("patient-a", "PATIENT"))
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("no token is 401")
    void noTokenIs401() {
        report("2026-12-01", "2026-12-02", null)
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a range over 31 days is 400 FIELD_INVALID")
    void rangeOver31DaysIsFieldInvalid() {
        report("2026-12-01", "2027-01-01", admin())
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID");
    }

    @Test
    @DisplayName("to before from is 400 FIELD_INVALID")
    void toBeforeFromIsFieldInvalid() {
        report("2026-12-02", "2026-12-01", admin())
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID");
    }
}
