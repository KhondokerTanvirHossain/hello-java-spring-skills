package com.elioo.appointment.integration.appointment;

import static com.elioo.appointment.integration.ApiSteps.BASE;
import static com.elioo.appointment.integration.ApiSteps.doctorToken;
import static com.elioo.appointment.integration.ApiSteps.patientToken;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.appointment.integration.ApiSteps;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Appointment's audit trail reaches the outbox in the use case's own transaction (GUIDE §17, accepted:
 * P46): the change and its audit event commit together, or neither does; a doctor's read of one
 * appointment is recorded once it succeeded and never when it failed. The relay is off here (the test
 * base), so the rows stay as the use cases wrote them, on {@code appointment.audit.v1}.
 */
@DisplayName("Appointment audit trail in the outbox, against real Postgres")
class AppointmentAuditIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String AUDIT_TOPIC = "appointment.audit.v1";
    private static final String PATIENT_URI = BASE + "/patient/appointments";
    private static final String DOCTOR_URI = BASE + "/doctor/appointments";
    private static final int RACE_ROUNDS = 20;

    @Autowired
    private JsonMapper mapper;

    private ApiSteps steps;
    private String patientId;
    private String doctorId;

    @BeforeEach
    void givenAPatientAndADoctor() {
        steps = new ApiSteps(webTestClient);
        patientId = steps.registerPatient("patient-a");
        doctorId = steps.registerDoctor("doctor-a", "Cardiology");
    }

    /** The audit events in the outbox, oldest first: each row's payload is the event the audit service reads. */
    private List<JsonNode> auditEvents() {
        List<String> payloads = databaseClient
                .sql("SELECT payload::text AS payload FROM appointment.outbox_event WHERE topic = :topic ORDER BY seq")
                .bind("topic", AUDIT_TOPIC)
                .map(row -> row.get("payload", String.class))
                .all().collectList().block();
        List<JsonNode> events = new ArrayList<>();
        payloads.forEach(payload -> events.add(mapper.readTree(payload)));
        return events;
    }

    private List<JsonNode> auditEventsOf(String appointmentId) {
        return auditEvents().stream().filter(event -> appointmentId.equals(event.path("entityId").asString())).toList();
    }

    private int doctorAccepts(String id) {
        return post(DOCTOR_URI + "/" + id + "/accept", doctorToken("doctor-a"));
    }

    private int patientCancels(String id) {
        return post(PATIENT_URI + "/" + id + "/cancel", patientToken("patient-a"));
    }

    private int post(String uri, String token) {
        return webTestClient.post().uri(uri)
                .headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectBody().returnResult().getStatus().value();
    }

    private void doctorReads(String id, String token, int status) {
        webTestClient.get().uri(DOCTOR_URI + "/" + id)
                .headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectStatus().isEqualTo(status);
    }

    @Test
    @DisplayName("a request writes one CREATED event with the appointment's fields, in its transaction")
    void auditsRequestAsCreated() {
        String id = steps.requestAppointment("patient-a", doctorId);

        assertThat(auditEvents()).singleElement().satisfies(event -> {
            assertThat(event.path("action").asString()).isEqualTo("CREATED");
            assertThat(event.path("entityType").asString()).isEqualTo("appointment");
            assertThat(event.path("entityId").asString()).isEqualTo(id);
            assertThat(event.path("subjectId").asString()).isEqualTo(patientId);
            assertThat(event.path("actor").asString()).isEqualTo("patient-a");
            assertThat(event.path("actorType").asString()).isEqualTo("USER");
            assertThat(event.path("changes").propertyNames())
                    .containsExactlyInAnyOrder("id", "patientId", "doctorId", "startsAt", "reason", "status");
            assertThat(event.path("changes").path("status").path("before").isNull()).isTrue();
            assertThat(event.path("changes").path("status").path("after").asString()).isEqualTo("REQUESTED");
        });
    }

    @Test
    @DisplayName("an accept writes one ACCEPTED event whose changes are exactly the status, REQUESTED to CONFIRMED")
    void auditsAcceptWithStatusBeforeAndAfter() {
        String id = steps.requestAppointment("patient-a", doctorId);

        assertThat(doctorAccepts(id)).isEqualTo(200);

        assertThat(auditEvents()).hasSize(2).last().satisfies(event -> {
            assertThat(event.path("action").asString()).isEqualTo("ACCEPTED");
            assertThat(event.path("entityId").asString()).isEqualTo(id);
            assertThat(event.path("subjectId").asString()).isEqualTo(patientId);
            assertThat(event.path("actor").asString()).isEqualTo("doctor-a");
            assertThat(event.path("changes").propertyNames()).containsExactly("status");
            assertThat(event.path("changes").path("status").path("before").asString()).isEqualTo("REQUESTED");
            assertThat(event.path("changes").path("status").path("after").asString()).isEqualTo("CONFIRMED");
        });
    }

    @Test
    @DisplayName("a doctor's read of one appointment writes one VIEWED event, VIEW_RECORD, by the doctor")
    void auditsDoctorReadAsSensitive() {
        String id = steps.requestAppointment("patient-a", doctorId);

        doctorReads(id, doctorToken("doctor-a"), 200);

        assertThat(auditEvents()).hasSize(2).last().satisfies(event -> {
            assertThat(event.path("action").asString()).isEqualTo("VIEWED");
            assertThat(event.path("purpose").asString()).isEqualTo("VIEW_RECORD");
            assertThat(event.path("actor").asString()).isEqualTo("doctor-a");
            assertThat(event.path("actorRoles").toString()).contains("DOCTOR");
            assertThat(event.path("entityId").asString()).isEqualTo(id);
            assertThat(event.path("subjectId").asString()).isEqualTo(patientId);
        });
    }

    @Test
    @DisplayName("another doctor's read of the appointment is 404 and writes no event")
    void doesNotAuditFailedRead() {
        String id = steps.requestAppointment("patient-a", doctorId);
        steps.registerDoctor("doctor-b", "Dermatology");
        int before = auditEvents().size();

        doctorReads(id, doctorToken("doctor-b"), 404);

        assertThat(auditEvents()).hasSize(before);
    }

    @Test
    @DisplayName("a refused change (409) writes no event and leaves the trail as it was")
    void noAuditRowWhenChangeRefused() {
        String id = steps.requestAppointment("patient-a", doctorId);
        assertThat(doctorAccepts(id)).isEqualTo(200);
        int before = auditEvents().size();

        assertThat(doctorAccepts(id)).isEqualTo(409);

        assertThat(auditEvents()).hasSize(before);
    }

    /**
     * A doctor's accept and the patient's cancel race for one REQUESTED appointment, twenty times. Each
     * change reads the appointment with the locking read, so the second one waits for the first and reads
     * what it committed: the audit rows, in outbox {@code seq} order, then form a chain (each row's
     * {@code status.before} is the previous row's {@code after}), the cancel is never refused (it is
     * allowed from REQUESTED and from CONFIRMED), and an accept is refused only after a cancel won. With a
     * plain read the loser works from the status it read before the winner committed, and is refused with
     * 409 although the domain allows it after the winner.
     */
    @Test
    @DisplayName("audit 'before' follows commit order under a race of accept and cancel on one appointment")
    void auditBeforeFollowsCommitOrderUnderRace() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                String id = steps.requestAppointment("patient-a", doctorId);
                CyclicBarrier start = new CyclicBarrier(2);
                Future<Integer> accept = pool.submit(raced(start, () -> doctorAccepts(id)));
                Future<Integer> cancel = pool.submit(raced(start, () -> patientCancels(id)));
                int accepted = accept.get(60, TimeUnit.SECONDS);
                int cancelled = cancel.get(60, TimeUnit.SECONDS);

                assertThat(cancelled).as("round %d: a cancel is allowed after any outcome of the accept", round).isEqualTo(200);
                assertThat(accepted).as("round %d: an accept is refused only after the cancel won", round).isIn(200, 409);

                List<JsonNode> trail = auditEventsOf(id);
                assertThat(trail).as("round %d: CREATED, then one row per change that returned 200", round)
                        .hasSize(accepted == 200 ? 3 : 2);
                String previousAfter = null;
                for (JsonNode event : trail) {
                    JsonNode status = event.path("changes").path("status");
                    if (previousAfter != null) {
                        assertThat(status.path("before").asString())
                                .as("round %d: %s's before is the previous row's after", round, event.path("action").asString())
                                .isEqualTo(previousAfter);
                    }
                    previousAfter = status.path("after").asString();
                }
                assertThat(previousAfter).as("round %d: the last row ends where the appointment is", round)
                        .isEqualTo("CANCELLED");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static Callable<Integer> raced(CyclicBarrier start, Callable<Integer> request) {
        return () -> {
            start.await(30, TimeUnit.SECONDS);
            return request.call();
        };
    }
}
