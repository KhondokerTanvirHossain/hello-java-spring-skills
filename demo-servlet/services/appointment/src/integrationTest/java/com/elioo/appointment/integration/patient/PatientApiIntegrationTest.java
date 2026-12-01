package com.elioo.appointment.integration.patient;

import static com.elioo.appointment.integration.ApiSteps.BASE;
import static com.elioo.appointment.integration.ApiSteps.patientToken;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.ApiSteps;

/** The caller's own patient profile, end to end against real Postgres (GUIDE §11). */
@DisplayName("Patient profile API against real Postgres")
class PatientApiIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = BASE + "/patient/me";

    private RestTestClient.ResponseSpec send(String method, String subject, String body) {
        RestTestClient.RequestBodySpec spec = restTestClient.method(HttpMethod.valueOf(method))
                .uri(URI)
                .headers(headers -> headers.setBearerAuth(patientToken(subject)));
        return body == null ? spec.exchange() : spec.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
    }

    @Test
    @DisplayName("register, read, update and delete one's own profile")
    void crud() {
        new ApiSteps(restTestClient).registerPatient("patient-a");

        send("GET", "patient-a", null).expectStatus().isOk()
                .expectBody().jsonPath("$.data.fullName").isEqualTo("Patient patient-a");
        send("PUT", "patient-a", """
                { "fullName": "Rahim Uddin", "dateOfBirth": "1991-01-01" }
                """).expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.fullName").isEqualTo("Rahim Uddin")
                .jsonPath("$.data.dateOfBirth").isEqualTo("1991-01-01");
        send("DELETE", "patient-a", null).expectStatus().isOk();
        send("GET", "patient-a", null).expectStatus().isNotFound()
                .expectBody().jsonPath("$.error.code").isEqualTo("PATIENT_NOT_FOUND");
    }

    @Test
    @DisplayName("a second registration is 409 CONFLICT with the catalogue's message, no submitted value; after a delete, registering again works")
    void oneLiveProfilePerCaller() {
        ApiSteps steps = new ApiSteps(restTestClient);
        steps.registerPatient("patient-a");

        send("POST", "patient-a", """
                { "fullName": "Again", "dateOfBirth": "1990-04-12" }
                """).expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("CONFLICT")
                .jsonPath("$.error.detail").isEqualTo("Conflicts with existing data");

        send("DELETE", "patient-a", null).expectStatus().isOk();
        steps.registerPatient("patient-a");
    }

    @Test
    @DisplayName("a date of birth after today is 400 PATIENT_DATE_OF_BIRTH_IN_FUTURE")
    void futureBirth() {
        send("POST", "patient-a", """
                { "fullName": "Rahim", "dateOfBirth": "%s" }
                """.formatted(LocalDate.now().plusDays(2))).expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error.code").isEqualTo("PATIENT_DATE_OF_BIRTH_IN_FUTURE");
    }

    @Test
    @DisplayName("one caller's profile is invisible to another: each reads only their own")
    void profilesAreSeparate() {
        new ApiSteps(restTestClient).registerPatient("patient-a");

        send("GET", "patient-b", null).expectStatus().isNotFound();
    }
}
