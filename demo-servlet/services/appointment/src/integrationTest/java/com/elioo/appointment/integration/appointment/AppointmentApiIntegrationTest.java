package com.elioo.appointment.integration.appointment;

import static com.elioo.appointment.integration.ApiSteps.BASE;
import static com.elioo.appointment.integration.ApiSteps.doctorToken;
import static com.elioo.appointment.integration.ApiSteps.patientToken;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.ApiSteps;

/** The appointment API end to end against real Postgres (GUIDE §11). */
@DisplayName("Appointment API against real Postgres")
class AppointmentApiIntegrationTest extends AbstractIntegrationTest {

    private static final String PATIENT_URI = BASE + "/patient/appointments";
    private static final String DOCTOR_URI = BASE + "/doctor/appointments";

    private ApiSteps steps;
    private String doctorId;

    @BeforeEach
    void givenAPatientAndADoctor() {
        steps = new ApiSteps(restTestClient);
        steps.registerPatient("patient-a");
        doctorId = steps.registerDoctor("doctor-a", "Cardiology");
    }

    private RestTestClient.ResponseSpec doctor(String subject, String id, String action) {
        return restTestClient.post().uri(DOCTOR_URI + "/" + id + "/" + action)
                .headers(headers -> headers.setBearerAuth(doctorToken(subject)))
                .exchange();
    }

    private RestTestClient.ResponseSpec cancel(String subject, String id) {
        return restTestClient.post().uri(PATIENT_URI + "/" + id + "/cancel")
                .headers(headers -> headers.setBearerAuth(patientToken(subject)))
                .exchange();
    }

    private String statusInDatabase(String id) {
        return jdbcClient.sql("SELECT status FROM appointment.appointment WHERE id = :id")
                .param("id", UUID.fromString(id))
                .query(String.class)
                .single();
    }

    @Nested
    @DisplayName("the lifecycle")
    class Lifecycle {

        @Test
        @DisplayName("request → the doctor sees it as REQUESTED → accept → CONFIRMED → the patient cancels → CANCELLED")
        void requestAcceptCancel() {
            String id = steps.requestAppointment("patient-a", doctorId);
            assertThat(statusInDatabase(id)).isEqualTo("REQUESTED");

            restTestClient.get().uri(DOCTOR_URI + "?status=REQUESTED")
                    .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data[0].id").isEqualTo(id)
                    .jsonPath("$.meta.pagination.totalElements").isEqualTo(1);

            doctor("doctor-a", id, "accept").expectStatus().isOk()
                    .expectBody().jsonPath("$.data.status").isEqualTo("CONFIRMED");
            assertThat(statusInDatabase(id)).isEqualTo("CONFIRMED");

            cancel("patient-a", id).expectStatus().isOk()
                    .expectBody().jsonPath("$.data.status").isEqualTo("CANCELLED");
            assertThat(statusInDatabase(id)).isEqualTo("CANCELLED");
        }

        @Test
        @DisplayName("a confirmed appointment cannot be accepted or declined again: 409 and the row is unchanged")
        void confirmedIsFinalForTheDoctor() {
            String id = steps.requestAppointment("patient-a", doctorId);
            doctor("doctor-a", id, "accept").expectStatus().isOk();

            doctor("doctor-a", id, "accept").expectStatus().isEqualTo(409)
                    .expectBody().jsonPath("$.error.code").isEqualTo("APPOINTMENT_STATUS_CONFLICT");
            doctor("doctor-a", id, "decline").expectStatus().isEqualTo(409);
            assertThat(statusInDatabase(id)).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("a declined appointment cannot be cancelled: 409")
        void declinedCannotBeCancelled() {
            String id = steps.requestAppointment("patient-a", doctorId);
            doctor("doctor-a", id, "decline").expectStatus().isOk()
                    .expectBody().jsonPath("$.data.status").isEqualTo("DECLINED");

            cancel("patient-a", id).expectStatus().isEqualTo(409);
            assertThat(statusInDatabase(id)).isEqualTo("DECLINED");
        }
    }

    @Nested
    @DisplayName("who may touch an appointment")
    class Access {

        @Test
        @DisplayName("the owner reads it; another patient gets 404, not 403, and cannot cancel it")
        void otherPatientGets404() {
            steps.registerPatient("patient-b");
            String id = steps.requestAppointment("patient-a", doctorId);

            restTestClient.get().uri(PATIENT_URI + "/" + id)
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.data.id").isEqualTo(id);
            restTestClient.get().uri(PATIENT_URI + "/" + id)
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-b")))
                    .exchange()
                    .expectStatus().isNotFound()
                    .expectBody().jsonPath("$.error.code").isEqualTo("APPOINTMENT_NOT_FOUND");
            cancel("patient-b", id).expectStatus().isNotFound();
            assertThat(statusInDatabase(id)).isEqualTo("REQUESTED");
        }

        @Test
        @DisplayName("the addressed doctor reads it; another doctor gets 404 and cannot accept it")
        void otherDoctorGets404() {
            steps.registerDoctor("doctor-b", "Neurology");
            String id = steps.requestAppointment("patient-a", doctorId);

            restTestClient.get().uri(DOCTOR_URI + "/" + id)
                    .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                    .exchange()
                    .expectStatus().isOk();
            restTestClient.get().uri(DOCTOR_URI + "/" + id)
                    .headers(headers -> headers.setBearerAuth(doctorToken("doctor-b")))
                    .exchange()
                    .expectStatus().isNotFound()
                    .expectBody().jsonPath("$.error.code").isEqualTo("APPOINTMENT_NOT_FOUND");
            doctor("doctor-b", id, "accept").expectStatus().isNotFound();
            assertThat(statusInDatabase(id)).isEqualTo("REQUESTED");
        }

        @Test
        @DisplayName("another doctor's list does not contain it")
        void otherDoctorsListIsEmpty() {
            steps.registerDoctor("doctor-b", "Neurology");
            steps.requestAppointment("patient-a", doctorId);

            restTestClient.get().uri(DOCTOR_URI)
                    .headers(headers -> headers.setBearerAuth(doctorToken("doctor-b")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data.length()").isEqualTo(0)
                    .jsonPath("$.meta.pagination.totalElements").isEqualTo(0);
        }

        @Test
        @DisplayName("a patient's token on a doctor route is 403 AUTH_FORBIDDEN (accepted: P20)")
        void patientTokenOnDoctorRoute() {
            String id = steps.requestAppointment("patient-a", doctorId);

            restTestClient.post().uri(DOCTOR_URI + "/" + id + "/accept")
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
            assertThat(statusInDatabase(id)).isEqualTo("REQUESTED");
        }

        @Test
        @DisplayName("without a token it is 401")
        void noTokenIs401() {
            restTestClient.get().uri(PATIENT_URI).exchange().expectStatus().isUnauthorized();
        }
    }

    @Nested
    @DisplayName("requesting")
    class Requesting {

        private RestTestClient.ResponseSpec request(String subject, String doctor, Instant startsAt) {
            return restTestClient.post().uri(PATIENT_URI)
                    .headers(headers -> headers.setBearerAuth(patientToken(subject)))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("""
                            { "doctorId": "%s", "startsAt": "%s" }
                            """.formatted(doctor, startsAt))
                    .exchange();
        }

        @Test
        @DisplayName("a start in the past is 400 APPOINTMENT_START_NOT_IN_FUTURE and stores nothing")
        void pastStart() {
            request("patient-a", doctorId, Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS))
                    .expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.error.code").isEqualTo("APPOINTMENT_START_NOT_IN_FUTURE");

            assertThat(jdbcClient.sql("SELECT count(*) FROM appointment.appointment").query(Long.class).single())
                    .isZero();
        }

        @Test
        @DisplayName("an unknown doctor is 404 DOCTOR_NOT_FOUND")
        void unknownDoctor() {
            request("patient-a", UUID.randomUUID().toString(), ApiSteps.tomorrow())
                    .expectStatus().isNotFound()
                    .expectBody().jsonPath("$.error.code").isEqualTo("DOCTOR_NOT_FOUND");
        }

        @Test
        @DisplayName("a caller with no patient profile is 404 PATIENT_NOT_FOUND")
        void noProfile() {
            request("nobody", doctorId, ApiSteps.tomorrow())
                    .expectStatus().isNotFound()
                    .expectBody().jsonPath("$.error.code").isEqualTo("PATIENT_NOT_FOUND");
        }

        @Test
        @DisplayName("a malformed id is 400 REQUEST_INVALID, not 500")
        void malformedId() {
            restTestClient.get().uri(PATIENT_URI + "/not-a-uuid")
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");
        }

        @Test
        @DisplayName("the patient's list pages by status")
        void listsByStatus() {
            String first = steps.requestAppointment("patient-a", doctorId);
            steps.requestAppointment("patient-a", doctorId);
            doctor("doctor-a", first, "accept").expectStatus().isOk();

            restTestClient.get().uri(PATIENT_URI + "?status=CONFIRMED")
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data.length()").isEqualTo(1)
                    .jsonPath("$.data[0].id").isEqualTo(first);
            restTestClient.get().uri(PATIENT_URI + "?size=1")
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data.length()").isEqualTo(1)
                    .jsonPath("$.meta.pagination.totalElements").isEqualTo(2)
                    .jsonPath("$.meta.pagination.totalPages").isEqualTo(2);
        }
    }
}
