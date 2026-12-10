package com.elioo.audit.tenant;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.elioo.audit.core.messaging.ResultSender;

import tools.jackson.databind.json.JsonMapper;

/**
 * Answers the registry's commands on {@code platform.tenant-command-result.v1} (R4): key {@code <tenant>:audit}, the
 * value of the result schema, written when the broker has acknowledged it. The service is {@code audit}, and so is
 * the context, the one this service holds a tenant's data in. A failure carries the exception's class name, never its
 * message, which can quote what the database held.
 */
public class TenantCommandResults {

    /** The result topic. */
    public static final String TOPIC = "platform.tenant-command-result.v1";
    static final String SERVICE = "audit";

    private final ResultSender sender;
    private final JsonMapper mapper;
    private final Clock clock;

    public TenantCommandResults(ResultSender sender, JsonMapper mapper, Clock clock) {
        this.sender = Objects.requireNonNull(sender, "sender");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The command was carried out. */
    public void succeeded(UUID commandId, String tenantId, String kind) {
        send(commandId, tenantId, kind, "succeeded", null, null);
    }

    /** An {@code export} was carried out: where the zip is, the SHA-256 of it (hex) and its size. */
    public void exported(UUID commandId, String tenantId, TenantExport.ExportedFile file) {
        send(commandId, tenantId, "export", "succeeded", null, file);
    }

    /** The command failed; {@code error} is the class of what failed. */
    public void failed(UUID commandId, String tenantId, String kind, Class<? extends Throwable> error) {
        send(commandId, tenantId, kind, "failed", error.getName(), null);
    }

    /** The command failed for a reason of its own, named by {@code error} ({@code exists}). */
    public void failed(UUID commandId, String tenantId, String kind, String error) {
        send(commandId, tenantId, kind, "failed", error, null);
    }

    private void send(UUID commandId, String tenantId, String kind, String status, String error,
            TenantExport.ExportedFile file) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("commandId", commandId.toString());
        value.put("tenantId", tenantId);
        value.put("kind", kind);
        value.put("service", SERVICE);
        value.put("context", SERVICE);
        value.put("status", status);
        value.put("location", file == null ? null : file.location());
        value.put("sha256", file == null ? null : file.sha256());
        value.put("bytes", file == null ? null : file.bytes());
        value.put("error", error);
        value.put("at", Instant.now(clock).toString());
        sender.send(TOPIC, tenantId + ":" + SERVICE, mapper.writeValueAsString(value));
    }
}
