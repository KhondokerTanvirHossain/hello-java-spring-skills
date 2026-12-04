package com.elioo.appointment.integration.appointment;

import static com.elioo.appointment.integration.ApiSteps.BASE;
import static com.elioo.appointment.integration.ApiSteps.doctorToken;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;

import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.ApiSteps;

import reactor.test.StepVerifier;

/**
 * Audit columns follow who did what, from the token and the Clock (GUIDE §9, decided: D11): the
 * patient who requested it created the row; the doctor who accepted it changed it last.
 */
@DisplayName("Appointment audit columns against real Postgres")
class AppointmentAuditingIntegrationTest extends AbstractIntegrationTest {

    private static final Instant REQUESTED_AT = Instant.parse("2026-11-30T08:00:00Z");
    private static final Instant ACCEPTED_AT = Instant.parse("2026-11-30T09:30:00Z");
    private static final AtomicReference<Instant> CLOCK_NOW = new AtomicReference<>(REQUESTED_AT);

    /** A clock the test moves forward, so "changed" can be told apart from "created". */
    @TestConfiguration
    static class TestClock {

        @Bean
        @Primary
        Clock movableClock() {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return CLOCK_NOW.get();
                }
            };
        }
    }

    @BeforeEach
    void startTheClock() {
        CLOCK_NOW.set(REQUESTED_AT);
    }

    @Test
    @DisplayName("created_* is the requesting patient at request time; updated_* is the accepting doctor at accept time")
    void auditFollowsTheActors() {
        ApiSteps steps = new ApiSteps(webTestClient);
        steps.registerPatient("patient-a");
        String doctorId = steps.registerDoctor("doctor-a", "Cardiology");
        AtomicReference<String> id = new AtomicReference<>();
        webTestClient.post().uri(BASE + "/patient/appointments")
                .headers(headers -> headers.setBearerAuth(ApiSteps.patientToken("patient-a")))
                .header(ApiSteps.IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "doctorId": "%s", "startsAt": "2026-12-01T10:00:00Z" }
                        """.formatted(doctorId))
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.id").value(value -> id.set(value.toString()));

        CLOCK_NOW.set(ACCEPTED_AT);
        webTestClient.post().uri(BASE + "/doctor/appointments/" + id.get() + "/accept")
                .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                .exchange()
                .expectStatus().isOk();

        StepVerifier.create(databaseClient.sql("""
                        SELECT created_by, created_at, updated_by, updated_at FROM appointment.appointment WHERE id = :id
                        """)
                        .bind("id", UUID.fromString(id.get()))
                        .map(row -> new Object[] {
                            row.get("created_by", String.class), row.get("created_at", OffsetDateTime.class),
                            row.get("updated_by", String.class), row.get("updated_at", OffsetDateTime.class)})
                        .one())
                .assertNext(row -> {
                    assertThat(row[0]).as("created_by").isEqualTo("patient-a");
                    assertThat(((OffsetDateTime) row[1]).toInstant()).as("created_at").isEqualTo(REQUESTED_AT);
                    assertThat(row[2]).as("updated_by").isEqualTo("doctor-a");
                    assertThat(((OffsetDateTime) row[3]).toInstant()).as("updated_at").isEqualTo(ACCEPTED_AT);
                })
                .verifyComplete();
    }
}
