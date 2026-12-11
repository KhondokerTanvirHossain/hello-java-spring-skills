package com.elioo.audit.adapter.in.messaging;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import com.elioo.audit.tenant.ExportExistsException;
import com.elioo.audit.tenant.TenantCommandResults;
import com.elioo.audit.tenant.TenantExport;
import com.elioo.audit.tenant.TenantRemoval;

import tools.jackson.databind.json.JsonMapper;

/** What the audit service does with each command on the registry's topic (T§5.7, R4). */
@DisplayName("TenantCommandListener")
class TenantCommandListenerTest {

    private final TenantRemoval removal = mock(TenantRemoval.class);
    private final TenantExport export = mock(TenantExport.class);
    private final TenantCommandResults results = mock(TenantCommandResults.class);
    private final TenantCommandListener listener = new TenantCommandListener(JsonMapper.builder().build(), removal,
            export, results);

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
    @DisplayName("a kind the service does not handle is ignored: no removal, no export, no answer")
    void otherKindsAreIgnored() {
        listener.onCommand(command("rotate-keys", "acme", UUID.randomUUID()));

        verifyNoInteractions(removal, export, results);
    }

    @Test
    @DisplayName("export writes the tenant's zip and answers succeeded with where it is, its hash and its size")
    void exportIsAnswered() {
        UUID id = UUID.randomUUID();
        TenantExport.ExportedFile file = new TenantExport.ExportedFile("file:/exports/acme/" + id + "/audit-audit.zip",
                "a".repeat(64), 1234);
        when(export.export("acme", id)).thenReturn(file);

        listener.onCommand(command("export", "acme", id));

        verify(results).exported(id, "acme", file);
        verifyNoInteractions(removal);
    }

    @Test
    @DisplayName("an export that fails is answered failed, with the failure's class; one that finds its object is answered exists")
    void failedExportIsAnswered() {
        UUID failing = UUID.randomUUID();
        UUID repeated = UUID.randomUUID();
        when(export.export("acme", failing)).thenThrow(new DataAccessResourceFailureException("db down"));
        when(export.export("acme", repeated)).thenThrow(new ExportExistsException("acme/" + repeated));

        listener.onCommand(command("export", "acme", failing));
        listener.onCommand(command("export", "acme", repeated));

        verify(results).failed(eq(failing), eq("acme"), eq("export"), eq(DataAccessResourceFailureException.class));
        verify(results).failed(repeated, "acme", "export", "exists");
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
