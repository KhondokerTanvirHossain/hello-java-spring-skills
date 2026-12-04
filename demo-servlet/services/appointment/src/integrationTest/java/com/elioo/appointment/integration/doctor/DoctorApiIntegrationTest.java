package com.elioo.appointment.integration.doctor;

import static com.elioo.appointment.integration.ApiSteps.BASE;
import static com.elioo.appointment.integration.ApiSteps.doctorToken;
import static com.elioo.appointment.integration.ApiSteps.patientToken;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.ApiSteps;

/** Doctor profiles and the directory, end to end against real Postgres (GUIDE §11). */
@DisplayName("Doctor API against real Postgres")
class DoctorApiIntegrationTest extends AbstractIntegrationTest {

    private static final String ME = BASE + "/doctor/me";
    private static final String DIRECTORY = BASE + "/patient/doctors";

    @Test
    @DisplayName("register, update and read one's own doctor profile")
    void ownProfile() {
        new ApiSteps(restTestClient).registerDoctor("doctor-a", "Cardiology");

        restTestClient.put().uri(ME)
                .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                .contentType(MediaType.APPLICATION_JSON)
                .body("""
                        { "fullName": "Dr. A", "specialty": "Neurology" }
                        """)
                .exchange()
                .expectStatus().isOk();
        restTestClient.get().uri(ME)
                .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.data.specialty").isEqualTo("Neurology");
    }

    @Test
    @DisplayName("the directory pages by name and narrows by specialty")
    void directory() {
        ApiSteps steps = new ApiSteps(restTestClient);
        steps.registerDoctor("doctor-c", "Cardiology");
        steps.registerDoctor("doctor-a", "Cardiology");
        steps.registerDoctor("doctor-b", "Neurology");

        restTestClient.get().uri(DIRECTORY + "?size=2")
                .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.length()").isEqualTo(2)
                .jsonPath("$.data[0].fullName").isEqualTo("Dr. doctor-a")
                .jsonPath("$.meta.pagination.totalElements").isEqualTo(3)
                .jsonPath("$.meta.pagination.totalPages").isEqualTo(2);
        restTestClient.get().uri(DIRECTORY + "?specialty=Cardiology")
                .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.meta.pagination.totalElements").isEqualTo(2);
    }

    @Test
    @DisplayName("a deleted doctor leaves the directory and can no longer be booked")
    void deletedDoctorIsGone() {
        ApiSteps steps = new ApiSteps(restTestClient);
        String doctorId = steps.registerDoctor("doctor-a", "Cardiology");
        steps.registerPatient("patient-a");

        restTestClient.delete().uri(ME)
                .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                .exchange()
                .expectStatus().isOk();

        restTestClient.get().uri(DIRECTORY + "/" + doctorId)
                .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error.code").isEqualTo("DOCTOR_NOT_FOUND");
        restTestClient.post().uri(BASE + "/patient/appointments")
                .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                .header(ApiSteps.IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body("""
                        { "doctorId": "%s", "startsAt": "%s" }
                        """.formatted(doctorId, ApiSteps.tomorrow()))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error.code").isEqualTo("DOCTOR_NOT_FOUND");
    }

    @Test
    @DisplayName("a doctor's token cannot read the patients' directory: 403")
    void doctorTokenOnDirectory() {
        restTestClient.get().uri(DIRECTORY)
                .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                .exchange()
                .expectStatus().isForbidden();
    }
}
