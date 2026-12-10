package com.elioo.tenants.tenant;

import java.time.Instant;
import java.util.UUID;

/**
 * One answer a service gave to a tenant command, a row of {@code registry.command_result}.
 *
 * @param commandId  the command's id
 * @param service    the service that answered
 * @param context    its bounded context, empty when it has none
 * @param kind       {@code export} or {@code remove-audit}
 * @param status     {@code succeeded} or {@code failed}
 * @param location   where an export was written, or null
 * @param sha256     the export's SHA-256, or null
 * @param bytes      the export's size, or null
 * @param error      why it failed, or null; never a secret
 * @param reportedAt when the service made the answer
 */
public record CommandResultRow(UUID commandId, String service, String context, String kind, String status, String location,
        String sha256, Long bytes, String error, Instant reportedAt) {
}
