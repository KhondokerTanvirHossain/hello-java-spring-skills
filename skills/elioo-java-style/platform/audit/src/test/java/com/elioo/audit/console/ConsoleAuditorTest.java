package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.elioo.audit.core.filters.MDCKeys;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.StreamForkedException;

import tools.jackson.databind.json.JsonMapper;

@DisplayName("ConsoleAuditor")
class ConsoleAuditorTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    /** Every console write waits at most this for a lock: what each stub and check below expects. */
    private static final Duration LOCK_WAIT = ConsoleAuditor.LOCK_WAIT;

    private final AuditEventStore store = mock(AuditEventStore.class);
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final ConsoleAuditor auditor =
            new ConsoleAuditor(store, mapper, Clock.fixed(NOW, ZoneOffset.UTC), "1.2.3");

    @BeforeEach
    void traceOfTheRequest() {
        MDC.put(MDCKeys.REQUEST_TRACE_ID, "0af7651916cd43dd8448eb211c80319c");
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    @DisplayName("the row is the console's own: service audit, entity console, actor type AUDITOR, the query as after")
    void rowShape() {
        UUID subject = UUID.randomUUID();
        Map<String, String> query = new LinkedHashMap<>();
        query.put("subjectId", subject.toString());
        query.put("from", "2026-12-01");

        auditor.record(ConsoleAuditor.Action.SEARCH, "auditor-1", List.of("auditor"), subject, query);

        ArgumentCaptor<IncomingAuditEvent> captured = ArgumentCaptor.forClass(IncomingAuditEvent.class);
        verify(store).append(eq("console"), isNull(), captured.capture(), eq(LOCK_WAIT));
        IncomingAuditEvent event = captured.getValue();
        assertThat(event.service()).isEqualTo("audit");
        assertThat(event.serviceVersion()).isEqualTo("1.2.3");
        assertThat(event.entityType()).isEqualTo("console");
        assertThat(event.entityId()).isNull();
        assertThat(event.subjectId()).isEqualTo(subject);
        assertThat(event.action()).isEqualTo("SEARCH");
        assertThat(event.actor()).isEqualTo("auditor-1");
        assertThat(event.actorType()).isEqualTo("AUDITOR");
        assertThat(event.actorRoles()).containsExactly("auditor");
        assertThat(event.occurredAt()).isEqualTo(NOW);
        assertThat(event.traceId()).isEqualTo("0af7651916cd43dd8448eb211c80319c");
        assertThat(event.changes().get("query").get("before").isNull()).isTrue();
        assertThat(event.changes().get("query").get("after").get("from").asString()).isEqualTo("2026-12-01");
        assertThat(event.changes().get("query").get("after").get("subjectId").asString()).isEqualTo(subject.toString());
    }

    @Test
    @DisplayName("an action with no query still says so: after is an empty object")
    void emptyQuery() {
        auditor.record(ConsoleAuditor.Action.SIGN_IN, "auditor-1", List.of("auditor"), null, null);

        ArgumentCaptor<IncomingAuditEvent> captured = ArgumentCaptor.forClass(IncomingAuditEvent.class);
        verify(store).append(eq("console"), isNull(), captured.capture(), eq(LOCK_WAIT));
        assertThat(captured.getValue().subjectId()).isNull();
        assertThat(captured.getValue().changes().get("query").get("after").isObject()).isTrue();
        assertThat(captured.getValue().changes().get("query").get("after").size()).isZero();
    }

    @Test
    @DisplayName("every record has its own UUIDv7 audit id, so dedupe never swallows a console row")
    void freshAuditIdEachTime() {
        auditor.record(ConsoleAuditor.Action.SIGN_IN, "a", List.of(), null, Map.of());
        auditor.record(ConsoleAuditor.Action.SIGN_IN, "a", List.of(), null, Map.of());

        ArgumentCaptor<IncomingAuditEvent> captured = ArgumentCaptor.forClass(IncomingAuditEvent.class);
        verify(store, times(2)).append(eq("console"), isNull(), captured.capture(), eq(LOCK_WAIT));
        List<IncomingAuditEvent> events = captured.getAllValues();
        assertThat(events.get(0).auditId()).isNotEqualTo(events.get(1).auditId());
        assertThat(events.get(0).auditId().version()).isEqualTo(7);
    }

    @Test
    @DisplayName("a forked stream is retried, up to three tries, with the same audit id")
    void retriesAForkedStream() {
        when(store.append(eq("console"), isNull(), any(), eq(LOCK_WAIT)))
                .thenThrow(new StreamForkedException("console"))
                .thenThrow(new StreamForkedException("console"))
                .thenReturn(AuditEventStore.Outcome.STORED);

        auditor.record(ConsoleAuditor.Action.EXPORT, "a", List.of("auditor"), null, Map.of());

        ArgumentCaptor<IncomingAuditEvent> captured = ArgumentCaptor.forClass(IncomingAuditEvent.class);
        verify(store, times(3)).append(eq("console"), isNull(), captured.capture(), eq(LOCK_WAIT));
        assertThat(captured.getAllValues().stream().map(IncomingAuditEvent::auditId).distinct())
                .as("one id, one row: a rolled-back try left nothing behind")
                .hasSize(1);
    }

    @Test
    @DisplayName("after three forked tries the action fails")
    void givesUpAfterThree() {
        when(store.append(eq("console"), isNull(), any(), eq(LOCK_WAIT)))
                .thenThrow(new StreamForkedException("console"));

        assertThatThrownBy(() -> auditor.record(ConsoleAuditor.Action.VERIFY, "a", List.of(), null, Map.of()))
                .isInstanceOf(StreamForkedException.class);
        verify(store, times(3)).append(eq("console"), isNull(), any(), eq(LOCK_WAIT));
    }

    @Test
    @DisplayName("any other failed write fails the action at once, with no retry")
    void failedWriteFailsTheAction() {
        when(store.append(eq("console"), isNull(), any(), eq(LOCK_WAIT)))
                .thenThrow(new IllegalStateException("database down"));

        assertThatThrownBy(() -> auditor.record(ConsoleAuditor.Action.SEARCH, "a", List.of(), null, Map.of()))
                .isInstanceOf(IllegalStateException.class);
        verify(store, times(1)).append(eq("console"), isNull(), any(), eq(LOCK_WAIT));
    }

    @Test
    @DisplayName("an action about a tenant is a row of <slug>/console with the tenant; the platform's own is a row of console")
    void tenantRowGoesToTheTenantsConsoleStream() {
        when(store.append(eq("acme/console"), eq("acme"), any(), eq(LOCK_WAIT)))
                .thenReturn(AuditEventStore.Outcome.STORED);

        auditor.record(ConsoleAuditor.Action.SEARCH, "acme", "auditor-1", List.of("auditor"), null, Map.of("q", "x"));
        auditor.record(ConsoleAuditor.Action.SEARCH, null, "auditor-2", List.of("auditor"), null, Map.of("q", "y"));

        ArgumentCaptor<IncomingAuditEvent> tenant = ArgumentCaptor.forClass(IncomingAuditEvent.class);
        verify(store).append(eq("acme/console"), eq("acme"), tenant.capture(), eq(LOCK_WAIT));
        assertThat(tenant.getValue().actor()).isEqualTo("auditor-1");
        assertThat(tenant.getValue().entityType()).isEqualTo("console");
        ArgumentCaptor<IncomingAuditEvent> platform = ArgumentCaptor.forClass(IncomingAuditEvent.class);
        verify(store).append(eq("console"), isNull(), platform.capture(), eq(LOCK_WAIT));
        assertThat(platform.getValue().actor()).isEqualTo("auditor-2");
    }

    @Test
    @DisplayName("an action about a removed tenant is refused: one refusal row in console naming the tenant, the action and"
            + " the reason, never the query's values or the subject, then RemovedTenantException")
    void removedTenantIsRefusedAndRecordedInConsole() {
        when(store.append(eq("gone/console"), eq("gone"), any(), eq(LOCK_WAIT)))
                .thenReturn(AuditEventStore.Outcome.TENANT_REMOVED);
        UUID subject = UUID.randomUUID();

        assertThatThrownBy(() -> auditor.record(ConsoleAuditor.Action.SEARCH, "gone", "auditor-1", List.of("auditor"),
                subject, Map.of("subjectId", subject.toString())))
                .isInstanceOf(RemovedTenantException.class);
        assertThatThrownBy(() -> auditor.record(ConsoleAuditor.Action.SIGN_IN, "gone", "auditor-1", List.of("auditor"),
                null, Map.of()))
                .isInstanceOf(RemovedTenantException.class);

        ArgumentCaptor<IncomingAuditEvent> refusals = ArgumentCaptor.forClass(IncomingAuditEvent.class);
        verify(store, times(2)).append(eq("console"), isNull(), refusals.capture(), eq(LOCK_WAIT));
        IncomingAuditEvent search = refusals.getAllValues().get(0);
        assertThat(search.action()).isEqualTo("ACCESS_REFUSED");
        assertThat(search.subjectId()).isNull();
        assertThat(search.changes().get("query").get("after").toString())
                .isEqualTo("{\"tenant\":\"gone\",\"action\":\"SEARCH\",\"reason\":\"a removed tenant\"}");
        assertThat(refusals.getAllValues().get(1).action()).isEqualTo("SIGN_IN_REFUSED");
    }

    @Test
    @DisplayName("inside a transaction it refuses, so a retry can never share a failed try's transaction")
    void refusesInsideATransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> auditor.record(ConsoleAuditor.Action.SEARCH, "a", List.of(), null, Map.of()))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        verifyNoInteractions(store);
    }
}
