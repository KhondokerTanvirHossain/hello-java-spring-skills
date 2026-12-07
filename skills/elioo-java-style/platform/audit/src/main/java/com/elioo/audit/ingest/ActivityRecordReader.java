package com.elioo.audit.ingest;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads one {@code gateway.activity.v1} record's value (spec §5.6) into an {@link ActivityRecord}, or
 * refuses it with {@link InvalidActivityRecordException} (GUIDE §17). The batch insert has no per-row
 * recovery, so one value the table refuses would be retried for ever: every value this returns is one the
 * insert accepts.
 * <ul>
 *   <li>one JSON object, UTF-8, nothing after it, no repeated key at any depth; unknown fields are ignored;</li>
 *   <li>required: {@code time} (an ISO-8601 instant from 2000-01-01 up to, not including, 3000-01-01),
 *       {@code method}, {@code route}, {@code status} (an integer 100 to 599), {@code durationMs} (an
 *       integer, 0 up to {@code Integer.MAX_VALUE});</li>
 *   <li>strings have no NUL character (Postgres text cannot hold one) and a bound, counted in chars:
 *       {@code method} 16, {@code route} 2048 as stored, every other 128. Past it the record is
 *       refused, never cut: a cut {@code userId} would name another user;</li>
 *   <li>{@code route} is masked again by {@link RouteSanitiser} before its bound is checked;</li>
 *   <li>{@code clientIp} that is not an IPv4 or IPv6 literal is stored as null: the record is still
 *       a true account of the request. An IPv6 literal is stored in the expanded form Java gives it.</li>
 * </ul>
 * A refusal's message names the field and the rule, never the value, which can be personal data.
 */
public final class ActivityRecordReader {

    static final int METHOD_MAX = 16;
    static final int ROUTE_MAX = 2048;
    static final int TEXT_MAX = 128;
    private static final Instant EARLIEST = Instant.parse("2000-01-01T00:00:00Z");
    private static final Instant LATEST = Instant.parse("3000-01-01T00:00:00Z");
    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final Pattern IPV4 = Pattern.compile(OCTET + "(\\." + OCTET + "){3}");
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9a-fA-F:.]{2,45}");

    /**
     * What a record read as.
     *
     * @param record         the record to store
     * @param routeSanitised whether the route sent was not as stored (a query, a fragment or a raw id)
     */
    public record Reading(ActivityRecord record, boolean routeSanitised) {
    }

    private final JsonMapper mapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * @param value the record's raw value; null (a tombstone) is refused
     * @throws InvalidActivityRecordException the value is not an activity record the table could hold
     */
    public Reading read(byte[] value) {
        if (value == null) {
            throw new InvalidActivityRecordException("the record has no value");
        }
        JsonNode event = parse(value);
        if (!event.isObject()) {
            throw new InvalidActivityRecordException("the value is not a JSON object");
        }
        Instant time = time(event);
        String method = text(event, "method", true, METHOD_MAX);
        String sent = text(event, "route", true, Integer.MAX_VALUE);
        RouteSanitiser.Result route = RouteSanitiser.sanitise(sent);
        checkStored("route", route.route(), ROUTE_MAX);
        ActivityRecord record = new ActivityRecord(time, text(event, "userId", false, TEXT_MAX), method,
                route.route(), integer(event, "status", 100, 599), integer(event, "durationMs", 0, Integer.MAX_VALUE),
                text(event, "traceId", false, TEXT_MAX), clientIp(event), text(event, "appVersion", false, TEXT_MAX),
                text(event, "platform", false, TEXT_MAX), text(event, "gatewayInstance", false, TEXT_MAX));
        return new Reading(record, route.changed());
    }

    private JsonNode parse(byte[] value) {
        try {
            return mapper.readTree(value);
        } catch (JacksonException e) {
            // Jackson's own message can quote the offending token; only where it failed is kept.
            throw new InvalidActivityRecordException("the value is not one well-formed UTF-8 JSON value without"
                    + " repeated keys (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** The field's node, or null when it is absent or JSON null; a required field must be there. */
    private static JsonNode field(JsonNode event, String name, boolean required) {
        JsonNode node = event.get(name);
        if (node == null || node.isNull()) {
            if (required) {
                throw new InvalidActivityRecordException(name + " is required");
            }
            return null;
        }
        return node;
    }

    private static String text(JsonNode event, String name, boolean required, int max) {
        JsonNode node = field(event, name, required);
        if (node == null) {
            return null;
        }
        if (!node.isString()) {
            throw new InvalidActivityRecordException(name + " must be a string");
        }
        String text = node.stringValue();
        if (required && text.isBlank()) {
            throw new InvalidActivityRecordException(name + " is required");
        }
        if (max != Integer.MAX_VALUE) {
            checkStored(name, text, max);
        } else if (text.indexOf('\0') >= 0) {
            throw new InvalidActivityRecordException(name + " must not contain a NUL character");
        }
        return text;
    }

    private static void checkStored(String name, String text, int max) {
        if (text.indexOf('\0') >= 0) {
            throw new InvalidActivityRecordException(name + " must not contain a NUL character");
        }
        if (text.length() > max) {
            throw new InvalidActivityRecordException(name + " must be at most " + max + " characters");
        }
    }

    private static int integer(JsonNode event, String name, int min, int max) {
        JsonNode node = field(event, name, true);
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() < min || node.intValue() > max) {
            throw new InvalidActivityRecordException(name + " must be an integer from " + min + " to " + max);
        }
        return node.intValue();
    }

    private static Instant time(JsonNode event) {
        JsonNode node = field(event, "time", true);
        if (!node.isString()) {
            throw new InvalidActivityRecordException("time must be a string");
        }
        try {
            Instant time = Instant.parse(node.stringValue());
            if (time.isBefore(EARLIEST) || !time.isBefore(LATEST)) {
                throw new InvalidActivityRecordException("time must fall in the years 2000 to 2999");
            }
            return time;
        } catch (DateTimeParseException e) {
            throw new InvalidActivityRecordException("time must be an ISO-8601 instant");
        }
    }

    /** The address as an IP literal, or null: never a name, so nothing here asks a resolver. */
    private static String clientIp(JsonNode event) {
        JsonNode node = field(event, "clientIp", false);
        if (node == null || !node.isString()) {
            return null;
        }
        String text = node.stringValue();
        if (IPV4.matcher(text).matches()) {
            return text;
        }
        // A colon and hex digits only: InetAddress reads it as an IPv6 literal, or fails; it never looks a name up.
        if (!text.contains(":") || !IPV6_CHARS.matcher(text).matches()) {
            return null;
        }
        try {
            return InetAddress.getByName(text).getHostAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
