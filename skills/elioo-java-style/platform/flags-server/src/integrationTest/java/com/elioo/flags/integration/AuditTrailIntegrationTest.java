package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.flags.audit.Actor;
import com.elioo.flags.audit.AuditEvent;
import com.elioo.flags.audit.AuditQuery;
import com.elioo.flags.audit.AuditTrail;
import com.elioo.flags.audit.TargetType;
import com.elioo.flags.core.util.Ids;

/**
 * {@link AuditTrail#find} (the audit page's query) and the two questions the registration asks of the
 * trail. Rows are inserted as the owner with chosen times, tagged by a per-test actor so no other
 * test's rows are seen.
 */
@DisplayName("Audit trail")
class AuditTrailIntegrationTest extends AbstractFlagsServerTest {

    @Autowired
    private AuditTrail trail;
    @Autowired
    private Clock clock;

    private final String tag = "a3-" + UUID.randomUUID();

    @AfterEach
    void cleanUp() {
        ownerJdbc().sql("DELETE FROM flags.audit_event WHERE actor LIKE :t OR target LIKE :t")
                .param("t", tag + "%").update();
    }

    @Test
    @DisplayName("target is a literal contains match: %, _ and backslash match themselves")
    void targetIsALiteralContainsMatch() {
        insert(tag, "x" + tag + "-50%-off", "2026-01-01T10:00:00Z");
        insert(tag, "x" + tag + "-50Xyoff", "2026-01-01T10:00:00Z");
        insert(tag, "x" + tag + "_a_b", "2026-01-01T10:00:00Z");
        insert(tag, "x" + tag + "-aXb", "2026-01-01T10:00:00Z");
        insert(tag, "x" + tag + "\\slash", "2026-01-01T10:00:00Z");

        assertThat(targets(query("50%", tag, null, null, 0))).containsExactly("x" + tag + "-50%-off");
        assertThat(targets(query("_a_", tag, null, null, 0))).containsExactly("x" + tag + "_a_b");
        assertThat(targets(query("\\s", tag, null, null, 0))).containsExactly("x" + tag + "\\slash");
        assertThat(targets(query(tag + "-50", tag, null, null, 0))).hasSize(2);
    }

    @Test
    @DisplayName("actor is an exact match")
    void actorIsExact() {
        insert(tag + "-ann", "t1", "2026-01-01T10:00:00Z");
        insert(tag + "-annie", "t2", "2026-01-01T10:00:00Z");

        assertThat(targets(query(null, tag + "-ann", null, null, 0))).containsExactly("t1");
    }

    @Test
    @DisplayName("from and to are UTC dates, both inclusive, and the result is newest first")
    void datesAreInclusiveAndNewestFirst() {
        insert(tag, "before", "2026-03-09T23:59:59Z");
        insert(tag, "first-moment", "2026-03-10T00:00:00Z");
        insert(tag, "last-moment", "2026-03-11T23:59:59Z");
        insert(tag, "after", "2026-03-12T00:00:00Z");

        List<AuditEvent> found = trail.find(query(null, tag, LocalDate.parse("2026-03-10"), LocalDate.parse("2026-03-11"), 0));

        assertThat(targets(found)).containsExactly("last-moment", "first-moment");
    }

    @Test
    @DisplayName("a null filter is ignored; pages hold 50 rows and count from 0")
    void nullFiltersAndPages() {
        for (int i = 0; i < 55; i++) {
            insert(tag, "row-%02d".formatted(i), "2026-02-01T00:00:00Z", i);
        }

        List<AuditEvent> first = trail.find(query(null, tag, null, null, 0));
        List<AuditEvent> second = trail.find(query(null, tag, null, null, 1));

        assertThat(first).hasSize(AuditQuery.PAGE_SIZE);
        assertThat(second).hasSize(5);
        assertThat(first.get(0).target()).isEqualTo("row-54");
        assertThat(second.get(4).target()).isEqualTo("row-00");
    }

    @Test
    @DisplayName("record keeps the actor, the JSON states and a null trace id outside a request")
    void recordWritesTheRow() {
        trail.record(new Actor(tag + "-rec", com.elioo.flags.audit.ActorType.USER), "UPDATE", TargetType.FEATURE, tag + "-f",
                Map.of("enable", true), Map.of("enable", false));

        AuditEvent event = trail.find(query(tag + "-f", null, null, null, 0)).get(0);

        assertThat(event.actor()).isEqualTo(tag + "-rec");
        assertThat(event.before()).contains("true");
        assertThat(event.after()).contains("false");
        assertThat(event.traceId()).isNull();
    }

    @Test
    @DisplayName("changedByUserSinceCreated: a user row after the latest CREATE, not before it")
    void changedByUserSinceCreated() {
        String uid = tag + "-flag";
        trail.record(new Actor("alice", com.elioo.flags.audit.ActorType.USER), "UPDATE", TargetType.FEATURE, uid, null, null);
        trail.record(Actor.registration("meds"), "CREATE", TargetType.FEATURE, uid, null, Map.of("enable", false));
        assertThat(trail.changedByUserSinceCreated(uid)).isFalse();

        trail.record(new Actor("alice", com.elioo.flags.audit.ActorType.USER), "ENABLE", TargetType.FEATURE, uid, null, null);

        assertThat(trail.changedByUserSinceCreated(uid)).isTrue();
        assertThat(trail.changedByUserSinceCreated(tag + "-other")).isFalse();
    }

    @Test
    @DisplayName("createdOffByRegistration: the latest CREATE is a registration's with enable false")
    void createdOffByRegistration() {
        String off = tag + "-off";
        String on = tag + "-on";
        String byUser = tag + "-user";
        trail.record(Actor.registration("meds"), "CREATE", TargetType.FEATURE, off, null, Map.of("enable", false));
        trail.record(Actor.registration("meds"), "CREATE", TargetType.FEATURE, on, null, Map.of("enable", true));
        trail.record(new Actor("alice", com.elioo.flags.audit.ActorType.USER), "CREATE", TargetType.FEATURE, byUser, null,
                Map.of("enable", false));

        assertThat(trail.createdOffByRegistration(off)).isTrue();
        assertThat(trail.createdOffByRegistration(on)).isFalse();
        assertThat(trail.createdOffByRegistration(byUser)).isFalse();
        assertThat(trail.createdOffByRegistration(tag + "-never")).isFalse();
    }

    private AuditQuery query(String target, String actor, LocalDate from, LocalDate to, int page) {
        return new AuditQuery(target, actor, from, to, page);
    }

    private List<String> targets(AuditQuery query) {
        return targets(trail.find(query));
    }

    private List<String> targets(List<AuditEvent> events) {
        return events.stream().map(AuditEvent::target).toList();
    }

    private void insert(String actor, String target, String at) {
        insert(actor, target, at, 0);
    }

    private void insert(String actor, String target, String at, int secondsOffset) {
        ownerJdbc().sql("""
                INSERT INTO flags.audit_event (id, at, actor, actor_type, action, target_type, target)
                VALUES (:id, :at, :actor, 'USER', 'UPDATE', 'FEATURE', :target)
                """)
                .param("id", Ids.newId())
                .param("at", OffsetDateTime.parse(at).plusSeconds(secondsOffset).withOffsetSameInstant(ZoneOffset.UTC))
                .param("actor", actor)
                .param("target", target)
                .update();
    }
}
