package com.elioo.appointment.integration.appointment;

import static com.elioo.appointment.integration.ApiSteps.BASE;
import static com.elioo.appointment.integration.ApiSteps.IDEMPOTENCY_KEY;
import static com.elioo.appointment.integration.ApiSteps.doctorToken;
import static com.elioo.appointment.integration.ApiSteps.patientToken;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.ApiSteps;

import reactor.test.StepVerifier;

/** The appointment API end to end against real Postgres (GUIDE §11). */
@DisplayName("Appointment API against real Postgres")
class AppointmentApiIntegrationTest extends AbstractIntegrationTest {

    private static final String PATIENT_URI = BASE + "/patient/appointments";
    private static final String DOCTOR_URI = BASE + "/doctor/appointments";

    private ApiSteps steps;
    private String doctorId;

    @BeforeEach
    void givenAPatientAndADoctor() {
        steps = new ApiSteps(webTestClient);
        steps.registerPatient("patient-a");
        doctorId = steps.registerDoctor("doctor-a", "Cardiology");
    }

    private WebTestClient.ResponseSpec doctor(String subject, String id, String action) {
        return webTestClient.post().uri(DOCTOR_URI + "/" + id + "/" + action)
                .headers(headers -> headers.setBearerAuth(doctorToken(subject)))
                .exchange();
    }

    private WebTestClient.ResponseSpec cancel(String subject, String id) {
        return webTestClient.post().uri(PATIENT_URI + "/" + id + "/cancel")
                .headers(headers -> headers.setBearerAuth(patientToken(subject)))
                .exchange();
    }

    private long count(String sql, String name, Object value) {
        return databaseClient.sql(sql)
                .bind(name, value)
                .map(row -> row.get("n", Long.class))
                .one()
                .block();
    }

    private String statusInDatabase(String id) {
        return databaseClient.sql("SELECT status FROM appointment.appointment WHERE id = :id")
                .bind("id", UUID.fromString(id))
                .map(row -> row.get("status", String.class))
                .one()
                .block();
    }

    @Nested
    @DisplayName("the lifecycle")
    class Lifecycle {

        @Test
        @DisplayName("request → the doctor sees it as REQUESTED → accept → CONFIRMED → the patient cancels → CANCELLED")
        void requestAcceptCancel() {
            String id = steps.requestAppointment("patient-a", doctorId);
            assertThat(statusInDatabase(id)).isEqualTo("REQUESTED");

            webTestClient.get().uri(DOCTOR_URI + "?status=REQUESTED")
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

            webTestClient.get().uri(PATIENT_URI + "/" + id)
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.data.id").isEqualTo(id);
            webTestClient.get().uri(PATIENT_URI + "/" + id)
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

            webTestClient.get().uri(DOCTOR_URI + "/" + id)
                    .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                    .exchange()
                    .expectStatus().isOk();
            webTestClient.get().uri(DOCTOR_URI + "/" + id)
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

            webTestClient.get().uri(DOCTOR_URI)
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

            webTestClient.post().uri(DOCTOR_URI + "/" + id + "/accept")
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
            assertThat(statusInDatabase(id)).isEqualTo("REQUESTED");
        }

        @Test
        @DisplayName("without a token it is 401")
        void noTokenIs401() {
            webTestClient.get().uri(PATIENT_URI).exchange().expectStatus().isUnauthorized();
        }
    }

    @Nested
    @DisplayName("requesting")
    class Requesting {

        private WebTestClient.ResponseSpec request(String subject, String doctor, Instant startsAt) {
            return webTestClient.post().uri(PATIENT_URI)
                    .headers(headers -> headers.setBearerAuth(patientToken(subject)))
                    .header(IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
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

            StepVerifier.create(databaseClient.sql("SELECT count(*) AS n FROM appointment.appointment")
                            .map(row -> row.get("n", Long.class)).one())
                    .expectNext(0L)
                    .verifyComplete();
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
            webTestClient.get().uri(PATIENT_URI + "/not-a-uuid")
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

            webTestClient.get().uri(PATIENT_URI + "?status=CONFIRMED")
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data.length()").isEqualTo(1)
                    .jsonPath("$.data[0].id").isEqualTo(first);
            webTestClient.get().uri(PATIENT_URI + "?size=1")
                    .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data.length()").isEqualTo(1)
                    .jsonPath("$.meta.pagination.totalElements").isEqualTo(2)
                    .jsonPath("$.meta.pagination.totalPages").isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("Idempotency-Key (GUIDE §6, §9, accepted: P44)")
    class IdempotentBooking {

        private WebTestClient.ResponseSpec book(String key, String body) {
            return webTestClient.post().uri(PATIENT_URI)
                    .headers(headers -> {
                        headers.setBearerAuth(patientToken("patient-a"));
                        if (key != null) {
                            headers.set(IDEMPOTENCY_KEY, key);
                        }
                    })
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .exchange();
        }

        private String body(String reason) {
            return """
                    { "doctorId": "%s", "startsAt": "%s", "reason": "%s" }
                    """.formatted(doctorId, ApiSteps.tomorrow(), reason);
        }

        /** Asserts a 201 and returns the booked id. */
        private String bookedId(WebTestClient.ResponseSpec response) {
            AtomicReference<String> id = new AtomicReference<>();
            response.expectStatus().isCreated()
                    .expectBody()
                    .jsonPath("$.data.id").value(value -> id.set(value.toString()));
            return id.get();
        }

        @Test
        @DisplayName("the same booking twice with one key books once: both 201 with the same id, one row")
        void sameBookingTwiceWithOneKeyBooksOnce() {
            String key = UUID.randomUUID().toString();
            String body = body("Follow-up");

            String first = bookedId(book(key, body));
            String retry = bookedId(book(key, body));

            assertThat(retry).isEqualTo(first);
            assertThat(count("SELECT count(*) AS n FROM appointment.appointment WHERE doctor_id = :d", "d",
                    UUID.fromString(doctorId))).isEqualTo(1L);
            assertThat(count("SELECT count(*) AS n FROM appointment.idempotency_key WHERE idem_key = :k", "k", key))
                    .isEqualTo(1L);
        }

        @Test
        @DisplayName("a booking without Idempotency-Key is 400 FIELD_REQUIRED, and nothing is stored")
        void missingKeyIs400() {
            book(null, body("Follow-up"))
                    .expectStatus().isBadRequest()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("FIELD_REQUIRED")
                    .jsonPath("$.error.detail").isEqualTo("Missing header: Idempotency-Key");

            assertThat(count("SELECT count(*) AS n FROM appointment.appointment WHERE doctor_id = :d", "d",
                    UUID.fromString(doctorId))).isZero();
        }

        @Test
        @DisplayName("the same key with another booking is 422 IDEMPOTENCY_KEY_REUSED")
        void differentBodyIs422() {
            String key = UUID.randomUUID().toString();
            bookedId(book(key, body("Follow-up")));

            book(key, body("Second opinion"))
                    .expectStatus().isEqualTo(422)
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("IDEMPOTENCY_KEY_REUSED");
            assertThat(count("SELECT count(*) AS n FROM appointment.appointment WHERE doctor_id = :d", "d",
                    UUID.fromString(doctorId))).isEqualTo(1L);
        }
    }
}
