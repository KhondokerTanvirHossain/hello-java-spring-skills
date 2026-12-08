package com.elioo.audit.adapter.in.messaging;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import com.elioo.audit.tenant.TenantCommandResults;
import com.elioo.audit.tenant.TenantRemoval;

import tools.jackson.databind.json.JsonMapper;

/** What the audit service does with each command on the registry's topic (T§5.7, R4). */
@DisplayName("TenantCommandListener")
class TenantCommandListenerTest {

    private final TenantRemoval removal = mock(TenantRemoval.class);
    private final TenantCommandResults results = mock(TenantCommandResults.class);
    private final TenantCommandListener listener = new TenantCommandListener(JsonMapper.builder().build(), removal,
            results);

    private static ConsumerRecord<String, String> command(String kind, String tenant, UUID id) {
        return raw("""
                {"commandId":"%s","tenantId":"%s","kind":"%s","at":"2026-12-09T08:00:00Z"}""".formatted(id, tenant, kind));
    }

    private static ConsumerRecord<String, String> raw(String value) {
        return new ConsumerRecord<>("platform.tenant-command.v1", 0, 3, "acme", value);
    }

    @Test
    @DisplayName("remove-audit removes the tenant's streams and answers succeeded")
    void removeAuditSucceeds() {
        UUID id = UUID.randomUUID();

        listener.onCommand(command("remove-audit", "acme", id));

        verify(removal).remove("acme", id);
        verify(results).succeeded(id, "acme", "remove-audit");
    }

    @Test
    @DisplayName("a removal that fails is answered failed, with the failure's class")
    void failedRemovalIsAnswered() {
        UUID id = UUID.randomUUID();
        doThrow(new DataAccessResourceFailureException("db down")).when(removal).remove("acme", id);

        listener.onCommand(command("remove-audit", "acme", id));

        verify(results).failed(eq(id), eq("acme"), eq("remove-audit"), eq(DataAccessResourceFailureException.class));
    }

    @Test
    @DisplayName("export is not this task's: it is ignored, as is any kind the service does not handle")
    void otherKindsAreIgnored() {
        listener.onCommand(command("export", "acme", UUID.randomUUID()));
        listener.onCommand(command("rotate-keys", "acme", UUID.randomUUID()));

        verifyNoInteractions(removal, results);
    }

    @Test
    @DisplayName("a value that is no command is skipped: not JSON, no tenant, a tenant that is not a slug, a bad id")
    void unreadableCommandsAreSkipped() {
        listener.onCommand(raw("not json"));
        listener.onCommand(raw(null));
        listener.onCommand(raw("{\"kind\":\"remove-audit\"}"));
        listener.onCommand(command("remove-audit", "%", UUID.randomUUID()));
        listener.onCommand(raw("""
                {"commandId":"nope","tenantId":"acme","kind":"remove-audit","at":"2026-12-09T08:00:00Z"}"""));

        verifyNoInteractions(removal, results);
    }
}
