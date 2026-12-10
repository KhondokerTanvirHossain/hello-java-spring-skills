package com.elioo.appointment.core.messaging;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A record's key (spec §5.1, P51): the entity's id as text, and with tenancy the tenant's slug before it,
 * {@code <slug>:<id>}, so one entity's records stay on one partition per tenant and two tenants' ids never share a key.
 * The same with and without tenancy: a consumer reads the id with {@code EventKey.parse(record.key()).id()} either way.
 *
 * @param tenantId the tenant's slug ({@code [a-z][a-z0-9-]{1,30}}); null for a service without tenancy
 * @param id       the entity's id
 */
public record EventKey(String tenantId, UUID id) {

    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");
    /** A UUID in its canonical text form: 36 characters. */
    private static final int UUID_LENGTH = 36;

    public EventKey {
        Objects.requireNonNull(id, "id");
        if (tenantId != null && !SLUG.matcher(tenantId).matches()) {
            throw new IllegalArgumentException("A tenant slug is [a-z][a-z0-9-]{1,30}");
        }
    }

    /**
     * Reads a record key: {@code <slug>:<uuid>}, or a bare {@code <uuid>}.
     *
     * @throws InvalidEventException the key is missing or neither form; the reason names the key, never its text
     */
    public static EventKey parse(String key) {
        if (key == null) {
            throw new InvalidEventException("key is missing");
        }
        int colon = key.indexOf(':');
        String tenant = colon < 0 ? null : key.substring(0, colon);
        String id = colon < 0 ? key : key.substring(colon + 1);
        if (tenant != null && !SLUG.matcher(tenant).matches()) {
            throw new InvalidEventException("key is not <tenant>:<UUID>: the tenant is not a slug");
        }
        if (id.length() != UUID_LENGTH) {
            throw new InvalidEventException("key is not a UUID or <tenant>:<UUID>");
        }
        try {
            return new EventKey(tenant, UUID.fromString(id));
        } catch (IllegalArgumentException notUuid) {
            throw new InvalidEventException("key is not a UUID or <tenant>:<UUID>");
        }
    }

    /** The key as a record carries it: {@code <slug>:<id>}, or the id alone without a tenant. */
    public String value() {
        return tenantId == null ? id.toString() : tenantId + ":" + id;
    }
}
