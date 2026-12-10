package com.elioo.gateway.tenant;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads one {@code platform.tenant.v1} value. A value that breaks the contract gives an empty result and the
 * caller counts it; unknown fields are ignored.
 */
public final class TenantRecordReader {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9-]{1,30}");
    private static final Pattern HOST = Pattern.compile(
            "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*");
    private static final int MAX_HOST_LENGTH = 253;

    private TenantRecordReader() {
    }

    /** The record for {@code value} under {@code key}, or empty when it breaks the contract. */
    public static Optional<TenantRecord> read(String key, byte[] value) {
        if (key == null || value == null) {
            return Optional.empty();
        }
        JsonNode root;
        try {
            root = JSON.readTree(value);
        } catch (JacksonException e) {
            return Optional.empty();
        }
        if (root == null || !root.isObject()) {
            return Optional.empty();
        }
        String id = text(root.get("id"));
        if (id == null || !SLUG.matcher(id).matches() || !id.equals(key)) {
            return Optional.empty();
        }
        Optional<TenantStatus> status = TenantStatus.fromWire(text(root.get("status")));
        Optional<Set<TenantMode>> modes = modes(root.get("modes"));
        Optional<List<String>> hosts = hosts(root.get("hosts"));
        Optional<TenantRecord.Identity> identity = identity(root.get("identity"));
        Optional<Instant> updatedAt = updatedAt(root.get("updatedAt"));
        if (status.isEmpty() || modes.isEmpty() || hosts.isEmpty() || identity.isEmpty() || updatedAt.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new TenantRecord(id, modes.get(), identity.get(), hosts.get(), status.get(),
                requestsPerSecond(root.get("limits")), updatedAt.get()));
    }

    private static Optional<Set<TenantMode>> modes(JsonNode node) {
        if (node == null || !node.isArray()) {
            return Optional.empty();
        }
        Set<TenantMode> modes = EnumSet.noneOf(TenantMode.class);
        for (JsonNode item : node) {
            Optional<TenantMode> mode = TenantMode.fromWire(text(item));
            if (mode.isEmpty()) {
                return Optional.empty();
            }
            modes.add(mode.get());
        }
        return Optional.of(Set.copyOf(modes));
    }

    private static Optional<List<String>> hosts(JsonNode node) {
        if (node == null || node.isNull()) {
            return Optional.of(List.of());
        }
        if (!node.isArray()) {
            return Optional.empty();
        }
        List<String> hosts = new ArrayList<>();
        for (JsonNode item : node) {
            String host = text(item);
            if (host == null || host.length() > MAX_HOST_LENGTH || !HOST.matcher(host).matches()) {
                return Optional.empty();
            }
            hosts.add(host);
        }
        return Optional.of(List.copyOf(hosts));
    }

    private static Optional<TenantRecord.Identity> identity(JsonNode node) {
        if (node == null || node.isNull()) {
            return Optional.of(new TenantRecord.Identity(null, null, List.of()));
        }
        if (!node.isObject()) {
            return Optional.empty();
        }
        List<String> clientIds = new ArrayList<>();
        JsonNode clients = node.get("clientIds");
        if (clients != null && !clients.isNull()) {
            if (!clients.isArray()) {
                return Optional.empty();
            }
            for (JsonNode item : clients) {
                String clientId = text(item);
                if (clientId == null || clientId.isBlank()) {
                    return Optional.empty();
                }
                clientIds.add(clientId);
            }
        }
        return Optional.of(new TenantRecord.Identity(blankToNull(text(node.get("realm"))),
                blankToNull(text(node.get("organizationId"))), List.copyOf(clientIds)));
    }

    private static Optional<Instant> updatedAt(JsonNode node) {
        if (node == null || node.isNull()) {
            return Optional.of(Instant.EPOCH);
        }
        try {
            return Optional.of(Instant.parse(node.asString()));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private static OptionalInt requestsPerSecond(JsonNode limits) {
        if (limits == null || !limits.isObject()) {
            return OptionalInt.empty();
        }
        JsonNode rps = limits.get("requestsPerSecond");
        if (rps == null || !rps.isIntegralNumber() || !rps.canConvertToInt() || rps.intValue() < 1) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(rps.intValue());
    }

    private static String text(JsonNode node) {
        return node != null && node.isString() ? node.asString() : null;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
