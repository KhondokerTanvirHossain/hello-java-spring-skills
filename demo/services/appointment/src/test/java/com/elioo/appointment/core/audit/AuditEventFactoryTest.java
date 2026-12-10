package com.elioo.appointment.core.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.security.Caller;

import tools.jackson.databind.json.JsonMapper;

/** One audit event per change or view, filled from the caller, the clock and the service (spec §5.1). */
@DisplayName("AuditEventFactory")
class AuditEventFactoryTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-04T09:12:44.120000789Z"), ZoneOffset.UTC);
    private static final UUID PATIENT = UUID.fromString("77aa0000-0000-7000-8000-000000000001");
    private static final UUID OTHER_PATIENT = UUID.fromString("77aa0000-0000-7000-8000-000000000002");
    private static final UUID APPOINTMENT = UUID.fromString("3f9c0000-0000-7000-8000-000000000003");

    record AppointmentView(@AuditSubject UUID patientId, String status) {
    }

    private final AuditEventFactory factory = new AuditEventFactory(CLOCK, MAPPER, "appointment", "1.4.2");
    private final AuditActor actor = AuditActor.of(new Caller("u1", Set.of("DOCTOR")));
    private final AuditTrace trace = new AuditTrace("4bf92f3577b34da6a3ce929d0e0e4736", "req-1");

    @Test
    @DisplayName("a change fills every field of the event")
    void changedFillsEveryField() {
        AuditEvent event = factory.changed("appointment", APPOINTMENT, new AppointmentView(PATIENT, "REQUESTED"),
                new AppointmentView(PATIENT, "CONFIRMED"), AuditAction.UPDATED, actor, trace);

        assertThat(event.auditId().version()).isEqualTo(7);
        assertThat(event.service()).isEqualTo("appointment");
        assertThat(event.serviceVersion()).isEqualTo("1.4.2");
        assertThat(event.entityType()).isEqualTo("appointment");
        assertThat(event.entityId()).isEqualTo(APPOINTMENT);
        assertThat(event.subjectId()).isEqualTo(PATIENT);
        assertThat(event.action()).isEqualTo("UPDATED");
        assertThat(event.actor()).isEqualTo("u1");
        assertThat(event.actorType()).isEqualTo(AuditActorType.USER);
        assertThat(event.actorRoles()).containsExactly("DOCTOR");
        assertThat(event.occurredAt()).isEqualTo(Instant.parse("2026-12-04T09:12:44.120000Z"));
        assertThat(event.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(event.clientRequestId()).isEqualTo("req-1");
        assertThat(event.changes()).containsOnlyKeys("status");
        assertThat(event.purpose()).isNull();
    }

    @Test
    @DisplayName("a delete takes the subject from the old state")
    void deleteTakesSubjectFromBefore() {
        AuditEvent event = factory.changed("appointment", APPOINTMENT, new AppointmentView(PATIENT, "CONFIRMED"),
                null, AuditAction.DELETED, actor, trace);

        assertThat(event.subjectId()).isEqualTo(PATIENT);
        assertThat(event.action()).isEqualTo("DELETED");
    }

    @Test
    @DisplayName("an entity type that is not lower-case kebab is refused")
    void entityTypeRefused() {
        assertThatThrownBy(() -> factory.changed("Appointment", APPOINTMENT, null,
                new AppointmentView(PATIENT, "X"), AuditAction.CREATED, actor, trace))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> factory.changed("a".repeat(41), APPOINTMENT, null,
                new AppointmentView(PATIENT, "X"), AuditAction.CREATED, actor, trace))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a view has action VIEWED, the purpose and no changes")
    void viewedHasActionViewedAndPurpose() {
        AuditEvent event = factory.viewed("appointment", APPOINTMENT, new AppointmentView(PATIENT, "CONFIRMED"),
                "VIEW_RECORD", actor, trace);

        assertThat(event.action()).isEqualTo("VIEWED");
        assertThat(event.purpose()).isEqualTo("VIEW_RECORD");
        assertThat(event.changes()).isNull();
        assertThat(event.subjectId()).isEqualTo(PATIENT);
        assertThatThrownBy(() -> factory.viewed("appointment", APPOINTMENT,
                new AppointmentView(PATIENT, "CONFIRMED"), "view", actor, trace))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a page view records one event per distinct subject, with no entity id")
    void pageRecordsOneViewPerSubject() {
        List<AppointmentView> page = List.of(new AppointmentView(PATIENT, "A"), new AppointmentView(OTHER_PATIENT, "B"),
                new AppointmentView(PATIENT, "C"), new AppointmentView(OTHER_PATIENT, "D"),
                new AppointmentView(PATIENT, "E"));

        List<AuditEvent> events = factory.viewedPage("appointment", page, "VIEW_RECORD", actor, trace);

        assertThat(events).hasSize(2);
        assertThat(events).extracting(AuditEvent::subjectId).containsExactlyInAnyOrder(PATIENT, OTHER_PATIENT);
        assertThat(events).allSatisfy(event -> {
            assertThat(event.entityId()).isNull();
            assertThat(event.changes()).isNull();
            assertThat(event.action()).isEqualTo("VIEWED");
        });
    }

    @Test
    @DisplayName("a page with no subjects records one event with a null subject; an empty page none")
    void pageGroupsNullSubjects() {
        record Plain(String name) {
        }

        List<AuditEvent> events = factory.viewedPage("lookup", List.of(new Plain("a"), new Plain("b")),
                "VIEW_RECORD", actor, trace);

        assertThat(events).hasSize(1);
        assertThat(events.getFirst().subjectId()).isNull();
        assertThat(factory.viewedPage("lookup", List.<Plain>of(), "VIEW_RECORD", actor, trace)).isEmpty();
    }

    @Test
    @DisplayName("the key is the entity type, a colon and the entity id")
    void keyIsTypeColonId() {
        AuditEvent event = factory.changed("appointment", APPOINTMENT, null, new AppointmentView(PATIENT, "X"),
                AuditAction.CREATED, actor, trace);

        assertThat(event.key()).isEqualTo("appointment:" + APPOINTMENT);
    }

    @Test
    @DisplayName("a page view keys by the entity type and the subject")
    void pageKeyUsesSubject() {
        AuditEvent event = factory.viewedPage("appointment", List.of(new AppointmentView(PATIENT, "X")),
                "VIEW_RECORD", actor, trace).getFirst();

        assertThat(event.key()).isEqualTo("appointment:" + PATIENT);
    }

    @Test
    @DisplayName("the tenant comes from the supplier, and starts the key (P51); without one the event has none")
    void tenantFromContext() {
        AuditEventFactory tenanted = new AuditEventFactory(CLOCK, MAPPER, "appointment", "1.4.2",
                () -> Optional.of("alpha"));

        AuditEvent changed = tenanted.changed("appointment", APPOINTMENT, null, new AppointmentView(PATIENT, "X"),
                AuditAction.CREATED, actor, trace);
        AuditEvent viewed = tenanted.viewed("appointment", APPOINTMENT, new AppointmentView(PATIENT, "X"),
                "VIEW_RECORD", actor, trace);
        AuditEvent paged = tenanted.viewedPage("appointment", List.of(new AppointmentView(PATIENT, "X")),
                "VIEW_RECORD", actor, trace).getFirst();

        assertThat(changed.tenantId()).isEqualTo("alpha");
        assertThat(viewed.tenantId()).isEqualTo("alpha");
        assertThat(paged.tenantId()).isEqualTo("alpha");
        assertThat(changed.key()).isEqualTo("alpha:appointment:" + APPOINTMENT);
        AuditEvent plain = factory.changed("appointment", APPOINTMENT, null, new AppointmentView(PATIENT, "X"),
                AuditAction.CREATED, actor, trace);
        assertThat(plain.tenantId()).isNull();
        assertThat(plain.key()).isEqualTo("appointment:" + APPOINTMENT);
    }

    @Test
    @DisplayName("the actor of a job is system:<job> with no roles; roles of a caller come sorted")
    void actors() {
        assertThat(AuditActor.system("reminder-job")).isEqualTo(
                new AuditActor("system:reminder-job", AuditActorType.SYSTEM, List.of()));
        assertThat(AuditActor.of(new Caller("u2", Set.of("NURSE", "DOCTOR"))).roles())
                .containsExactly("DOCTOR", "NURSE");
    }
}
