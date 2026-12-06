package com.elioo.appointment.integration.appointment;

import static com.elioo.appointment.integration.ApiSteps.BASE;
import static com.elioo.appointment.integration.ApiSteps.IDEMPOTENCY_KEY;
import static com.elioo.appointment.integration.ApiSteps.doctorToken;
import static com.elioo.appointment.integration.ApiSteps.patientToken;
import static com.elioo.appointment.integration.ApiSteps.tomorrow;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.appointment.appointment.adapter.out.messaging.AppointmentChangeAdapter;
import com.elioo.appointment.appointment.application.port.out.AppointmentChangePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.core.messaging.ChangeType;
import com.elioo.appointment.integration.ApiSteps;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;

import reactor.core.publisher.Mono;

/**
 * An appointment's change reaches the outbox in the use case's own transaction (GUIDE §16,
 * accepted: P50): the row and its event commit together, or neither does. Each of the four use
 * cases that write an appointment publishes it, at the version its write gave it. The relay is off
 * here (the test base), so the rows stay as the use cases wrote them.
 */
@DisplayName("Appointment changes in the outbox, against real Postgres")
@Import(AppointmentOutboxIntegrationTest.FailAfterWriting.class)
class AppointmentOutboxIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = "appointment.appointment.v1";
    private static final String PATIENT_URI = BASE + "/patient/appointments";
    private static final String DOCTOR_URI = BASE + "/doctor/appointments";

    @Autowired
    private FailingChangePort changePort;

    private ApiSteps steps;
    private String doctorId;

    /** One outbox row, as the test reads it. */
    record OutboxRow(String topic, String key, String version, String change, String dataId) { }

    /** The real adapter, then an error when a test asks for one: the use case fails after its outbox write. */
    static final class FailingChangePort implements AppointmentChangePort {

        private final AppointmentChangeAdapter adapter;
        private final AtomicBoolean failNext = new AtomicBoolean();
        private final AtomicInteger written = new AtomicInteger();

        FailingChangePort(AppointmentChangeAdapter adapter) {
            this.adapter = adapter;
        }

        @Override
        public Mono<Void> changed(Appointment appointment, ChangeType change) {
            return adapter.changed(appointment, change)
                    .then(Mono.fromRunnable(written::incrementAndGet))
                    .then(Mono.defer(() -> failNext.getAndSet(false)
                            ? Mono.<Void>error(new IllegalStateException("the use case fails after the outbox write (test)"))
                            : Mono.<Void>empty()));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FailAfterWriting {

        @Bean
        @Primary
        FailingChangePort failingChangePort(AppointmentChangeAdapter adapter) {
            return new FailingChangePort(adapter);
        }
    }

    @BeforeEach
    void givenAPatientAndADoctor() {
        changePort.failNext.set(false);
        steps = new ApiSteps(webTestClient);
        steps.registerPatient("patient-a");
        doctorId = steps.registerDoctor("doctor-a", "Cardiology");
    }

    private List<OutboxRow> outbox() {
        return databaseClient.sql("""
                        SELECT topic, event_key, payload->>'version' AS version, payload->>'change' AS change,
                               payload->'data'->>'appointmentId' AS data_id
                        FROM appointment.outbox_event WHERE topic = 'appointment.appointment.v1' ORDER BY seq
                        """)
                .map(row -> new OutboxRow(row.get("topic", String.class), row.get("event_key", String.class),
                        row.get("version", String.class), row.get("change", String.class),
                        row.get("data_id", String.class)))
                .all().collectList().block();
    }

    private WebTestClient.ResponseSpec doctor(String id, String action) {
        return webTestClient.post().uri(DOCTOR_URI + "/" + id + "/" + action)
                .headers(headers -> headers.setBearerAuth(doctorToken("doctor-a")))
                .exchange();
    }

    private WebTestClient.ResponseSpec cancel(String id) {
        return webTestClient.post().uri(PATIENT_URI + "/" + id + "/cancel")
                .headers(headers -> headers.setBearerAuth(patientToken("patient-a")))
                .exchange();
    }

    private String statusAndVersion(String id) {
        return databaseClient.sql("SELECT status, version FROM appointment.appointment WHERE id = :id")
                .bind("id", UUID.fromString(id))
                .map(row -> row.get("status", String.class) + "@" + row.get("version", Long.class))
                .one().block();
    }

    private static OutboxRow created(String id) {
        return new OutboxRow(TOPIC, id, "1", "CREATED", id);
    }

    @Test
    @DisplayName("request writes one CREATED event at version 1, keyed by the new id")
    void publishesChangeInSameTransaction() {
        String id = steps.requestAppointment("patient-a", doctorId);

        assertThat(outbox()).containsExactly(created(id));
        assertThat(statusAndVersion(id)).isEqualTo("REQUESTED@1");
    }

    @Test
    @DisplayName("accept writes CONFIRMED at version 2, after the request's CREATED at 1")
    void acceptPublishesChangeInSameTransaction() {
        String id = steps.requestAppointment("patient-a", doctorId);

        doctor(id, "accept").expectStatus().isOk();

        assertThat(outbox()).containsExactly(created(id), new OutboxRow(TOPIC, id, "2", "CONFIRMED", id));
        assertThat(statusAndVersion(id)).isEqualTo("CONFIRMED@2");
    }

    @Test
    @DisplayName("decline writes DECLINED at version 2, after the request's CREATED at 1")
    void declinePublishesChangeInSameTransaction() {
        String id = steps.requestAppointment("patient-a", doctorId);

        doctor(id, "decline").expectStatus().isOk();

        assertThat(outbox()).containsExactly(created(id), new OutboxRow(TOPIC, id, "2", "DECLINED", id));
        assertThat(statusAndVersion(id)).isEqualTo("DECLINED@2");
    }

    @Test
    @DisplayName("cancel writes CANCELLED at version 2, after the request's CREATED at 1")
    void cancelPublishesChangeInSameTransaction() {
        String id = steps.requestAppointment("patient-a", doctorId);

        cancel(id).expectStatus().isOk();

        assertThat(outbox()).containsExactly(created(id), new OutboxRow(TOPIC, id, "2", "CANCELLED", id));
        assertThat(statusAndVersion(id)).isEqualTo("CANCELLED@2");
    }

    @Test
    @DisplayName("a refused transition writes no event and leaves the version")
    void refusedTransitionPublishesNothing() {
        String id = steps.requestAppointment("patient-a", doctorId);
        doctor(id, "decline").expectStatus().isOk();

        cancel(id).expectStatus().isEqualTo(409);

        assertThat(outbox()).extracting(OutboxRow::change).containsExactly("CREATED", "DECLINED");
        assertThat(statusAndVersion(id)).isEqualTo("DECLINED@2");
    }

    @Test
    @DisplayName("a request that fails after its outbox write leaves neither the appointment nor the event")
    void nothingAfterARollback() {
        int writtenBefore = changePort.written.get();
        changePort.failNext.set(true);

        webTestClient.post().uri(PATIENT_URI)
                .headers(headers -> {
                    headers.setBearerAuth(patientToken("patient-a"));
                    headers.set(IDEMPOTENCY_KEY, UUID.randomUUID().toString());
                })
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "doctorId": "%s", "startsAt": "%s", "reason": "Follow-up" }
                        """.formatted(doctorId, tomorrow()))
                .exchange()
                .expectStatus().is5xxServerError();

        assertThat(changePort.written.get()).as("the adapter wrote the event before the failure").isEqualTo(writtenBefore + 1);
        assertThat(databaseClient.sql("SELECT count(*) AS n FROM appointment.appointment")
                .map(row -> row.get("n", Long.class)).one().block()).isZero();
        assertThat(outbox()).isEmpty();
    }

    @Test
    @DisplayName("an accept that fails after its outbox write leaves the appointment REQUESTED at version 1")
    void nothingAfterARollbackOfAStatusChange() {
        String id = steps.requestAppointment("patient-a", doctorId);
        int writtenBefore = changePort.written.get();
        changePort.failNext.set(true);

        doctor(id, "accept").expectStatus().is5xxServerError();

        assertThat(changePort.written.get()).as("the adapter wrote the event before the failure").isEqualTo(writtenBefore + 1);
        assertThat(statusAndVersion(id)).isEqualTo("REQUESTED@1");
        assertThat(outbox()).containsExactly(created(id));
    }
}
