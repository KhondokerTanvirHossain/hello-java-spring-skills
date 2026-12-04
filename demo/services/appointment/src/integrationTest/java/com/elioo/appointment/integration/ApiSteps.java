package com.elioo.appointment.integration;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.appointment.integration.security.TestJwts;

/**
 * The steps the appointment tests share, through the API only: a test gets its patients, doctors
 * and appointments the way a client would, so no test depends on a table's shape.
 */
public final class ApiSteps {

    public static final String BASE = "/api/v1/appointment";
    /** A booking is idempotent (accepted: P44): each one sends its own key. */
    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final WebTestClient client;

    public ApiSteps(WebTestClient client) {
        this.client = client;
    }

    public static String patientToken(String subject) {
        return TestJwts.token(subject, "PATIENT");
    }

    public static String doctorToken(String subject) {
        return TestJwts.token(subject, "DOCTOR");
    }

    /** A start the domain accepts: tomorrow, to the second. */
    public static Instant tomorrow() {
        return Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    /** Registers a patient profile for {@code subject}; returns its id. */
    public String registerPatient(String subject) {
        return post(BASE + "/patient/me", patientToken(subject), """
                { "fullName": "Patient %s", "dateOfBirth": "1990-04-12" }
                """.formatted(subject));
    }

    /** Registers a doctor profile for {@code subject}; returns its id. */
    public String registerDoctor(String subject, String specialty) {
        return post(BASE + "/doctor/me", doctorToken(subject), """
                { "fullName": "Dr. %s", "specialty": "%s" }
                """.formatted(subject, specialty));
    }

    /**
     * {@code patientSubject} requests an appointment with {@code doctorId} tomorrow, with a fresh
     * Idempotency-Key; returns its id.
     */
    public String requestAppointment(String patientSubject, String doctorId) {
        return post(BASE + "/patient/appointments", patientToken(patientSubject), """
                { "doctorId": "%s", "startsAt": "%s", "reason": "Follow-up" }
                """.formatted(doctorId, tomorrow()),
                headers -> headers.set(IDEMPOTENCY_KEY, UUID.randomUUID().toString()));
    }

    private String post(String uri, String token, String body) {
        return post(uri, token, body, headers -> { });
    }

    private String post(String uri, String token, String body, Consumer<HttpHeaders> moreHeaders) {
        AtomicReference<String> id = new AtomicReference<>();
        client.post().uri(uri)
                .headers(headers -> {
                    headers.setBearerAuth(token);
                    moreHeaders.accept(headers);
                })
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.id").value(value -> id.set(value.toString()));
        return id.get();
    }
}
