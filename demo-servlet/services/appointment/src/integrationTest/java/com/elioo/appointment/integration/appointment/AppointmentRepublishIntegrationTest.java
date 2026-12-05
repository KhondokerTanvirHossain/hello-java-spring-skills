package com.elioo.appointment.integration.appointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.appointment.appointment.adapter.out.messaging.AppointmentChangedV1;
import com.elioo.appointment.appointment.application.service.AppointmentRepublishService;
import com.elioo.appointment.core.messaging.ChangeType;
import com.elioo.appointment.core.messaging.OutboxWriter;
import com.elioo.appointment.integration.ApiSteps;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;

/**
 * Republishing {@code appointment.appointment.v1} against real Postgres (GUIDE §16, accepted: P50):
 * every live appointment is written to the outbox once, as {@code UPDATED} at its current version,
 * a page of {@value AppointmentRepublishService#PAGE_SIZE} per transaction; a soft-deleted one is
 * not. Each page is read {@code FOR SHARE}, so a change written but not yet committed is
 * republished after its own event, at its newer version.
 */
@DisplayName("Republishing appointments, against real Postgres")
class AppointmentRepublishIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = "appointment.appointment.v1";
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Autowired
    private AppointmentRepublishService republisher;

    @Autowired
    private OutboxWriter writer;

    @Autowired
    private TransactionTemplate transaction;

    private ApiSteps steps;
    private String patientId;
    private String doctorId;

    /** An outbox row as the test compares it. */
    record Written(String key, String change, long version) { }

    @BeforeEach
    void givenAPatientAndADoctor() {
        steps = new ApiSteps(restTestClient);
        patientId = steps.registerPatient("patient-a");
        doctorId = steps.registerDoctor("doctor-a", "Cardiology");
    }

    private void accept(String id) {
        restTestClient.post().uri(ApiSteps.BASE + "/doctor/appointments/" + id + "/accept")
                .headers(headers -> headers.setBearerAuth(ApiSteps.doctorToken("doctor-a")))
                .exchange()
                .expectStatus().isOk();
    }

    /** {@code count} more live appointments of the patient and doctor, inserted in one statement. */
    private void insertLive(int count) {
        jdbcClient.sql("""
                        INSERT INTO appointment.appointment (id, patient_id, doctor_id, starts_at, status, created_by,
                                                             created_at, updated_by, updated_at)
                        SELECT gen_random_uuid(), :patient, :doctor, now() + interval '1 day', 'REQUESTED', 'seeder',
                               now(), 'seeder', now()
                        FROM generate_series(1, :count)
                        """)
                .param("patient", UUID.fromString(patientId))
                .param("doctor", UUID.fromString(doctorId))
                .param("count", count)
                .update();
    }

    private void softDelete(String id) {
        jdbcClient.sql("UPDATE appointment.appointment SET deleted_at = now() WHERE id = :id")
                .param("id", UUID.fromString(id))
                .update();
    }

    private void clearOutbox() {
        jdbcClient.sql("DELETE FROM appointment.outbox_event").update();
    }

    private List<Written> written() {
        return jdbcClient.sql("""
                        SELECT event_key, payload->>'change' AS change, (payload->>'version')::bigint AS version
                        FROM appointment.outbox_event WHERE topic = :topic ORDER BY seq
                        """)
                .param("topic", TOPIC)
                .query((rs, rowNum) -> new Written(rs.getString("event_key"), rs.getString("change"),
                        rs.getLong("version")))
                .list();
    }

    /** The sessions of this database waiting for a row lock. */
    private long lockWaiters() {
        return jdbcClient.sql("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                        + " AND wait_event_type = 'Lock'")
                .query(Long.class)
                .single();
    }

    @Test
    @DisplayName("every live appointment is written once, as UPDATED at its current version, over more than one page")
    void republishWritesEveryLiveAppointmentOnce() {
        String accepted = steps.requestAppointment("patient-a", doctorId);
        accept(accepted);
        String requested = steps.requestAppointment("patient-a", doctorId);
        String deleted = steps.requestAppointment("patient-a", doctorId);
        softDelete(deleted);
        insertLive(AppointmentRepublishService.PAGE_SIZE);
        clearOutbox();
        int live = AppointmentRepublishService.PAGE_SIZE + 2;

        long count = republisher.republishAll();

        assertThat(count).isEqualTo(live);
        List<Written> written = written();
        assertThat(written).hasSize(live);
        assertThat(written).extracting(Written::key).doesNotHaveDuplicates().doesNotContain(deleted);
        assertThat(written).extracting(Written::change).containsOnly("UPDATED");
        assertThat(written).filteredOn(row -> row.key().equals(accepted)).extracting(Written::version).containsExactly(2L);
        assertThat(written).filteredOn(row -> row.key().equals(requested)).extracting(Written::version).containsExactly(1L);
        assertThat(republisher.topic()).isEqualTo(TOPIC);
    }

    @Test
    @DisplayName("an appointment an uncommitted change holds is republished after that change's event, at its newer version")
    void republishWaitsForAnUncommittedChange() throws Exception {
        String id = steps.requestAppointment("patient-a", doctorId);
        clearOutbox();
        UUID key = UUID.fromString(id);
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        // A status change and its event, written but not committed until the test says so.
        CompletableFuture<Void> change = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
            jdbcClient.sql("UPDATE appointment.appointment SET status = 'CONFIRMED', version = version + 1 WHERE id = :id")
                    .param("id", key)
                    .update();
            writer.write(TOPIC, key, ChangeType.of("CONFIRMED"), 2,
                    new AppointmentChangedV1(key, UUID.fromString(doctorId), UUID.fromString(patientId),
                            ApiSteps.tomorrow(), "CONFIRMED"));
            changed.countDown();
            try {
                assertThat(commit.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }));
        assertThat(changed.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Long> republish = CompletableFuture.supplyAsync(republisher::republishAll);
        // Either it waits for the change's lock, or (reading without a lock) it has already finished.
        await().atMost(WAIT).until(() -> republish.isDone() || lockWaiters() > 0);
        commit.countDown();
        change.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(republish.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(1);

        // In seq order, as the relay sends them: the key's last record is its newest version.
        assertThat(written()).extracting(Written::change).containsExactly("CONFIRMED", "UPDATED");
        assertThat(written()).extracting(Written::version).containsExactly(2L, 2L);
    }
}
