package com.elioo.audit.chain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * The one text a row's hash is taken over (GUIDE §17), pinned by ChainHashTest's vector: the same row
 * gives the same bytes on any machine, before and after a round trip through Postgres.
 *
 * <ul>
 *   <li>keys are the column names, sorted by code point at every depth; no whitespace;</li>
 *   <li>strings escape only {@code "}, {@code \} and characters below U+0020 ({@code \b \f \n \r \t},
 *       else {@code &#92;u00XX}); other text stays literal;</li>
 *   <li>integers as plain decimals; other numbers without trailing zeros or an exponent ({@code 5.50}
 *       is {@code 5.5}, {@code 1E+3} is {@code 1000}), so jsonb's own spelling never matters;</li>
 *   <li>times in UTC with six fraction digits; null kept; arrays in order;</li>
 *   <li>refused ({@link IllegalArgumentException}): a float node, and a number beyond Postgres numeric's
 *       limits (131072 digits before the point, 16383 after).</li>
 * </ul>
 *
 * <p>A number is taken from the node as read: whoever reads {@code changes} to hash it (the ingest
 * reader, the verifier) reads fractions as BigDecimal, or a long fraction would lose digits one way only.
 */
public final class CanonicalJson {

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);
    /** Postgres numeric's limits: digits before and after the decimal point. */
    private static final int MAX_INTEGER_DIGITS = 131_072;
    private static final int MAX_FRACTION_DIGITS = 16_383;
    private static final Comparator<String> BY_CODE_POINT =
            (a, b) -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray());

    private CanonicalJson() {
    }

    public static String of(ChainRow row) {
        Map<String, Object> fields = new TreeMap<>(BY_CODE_POINT);
        fields.put("stream", row.stream());
        fields.put("seq", row.seq());
        fields.put("audit_id", row.auditId());
        fields.put("service", row.service());
        fields.put("service_version", row.serviceVersion());
        fields.put("entity_type", row.entityType());
        fields.put("entity_id", row.entityId());
        fields.put("subject_id", row.subjectId());
        fields.put("action", row.action());
        fields.put("actor", row.actor());
        fields.put("actor_type", row.actorType());
        fields.put("actor_roles", row.actorRoles());
        fields.put("occurred_at", row.occurredAt());
        fields.put("received_at", row.receivedAt());
        fields.put("trace_id", row.traceId());
        fields.put("client_request_id", row.clientRequestId());
        fields.put("changes", row.changes());
        fields.put("purpose", row.purpose());
        StringBuilder out = new StringBuilder(512);
        writeObject(fields, out);
        return out.toString();
    }

    private static void writeObject(Map<String, ?> sorted, StringBuilder out) {
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, ?> field : sorted.entrySet()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            writeString(field.getKey(), out);
            out.append(':');
            write(field.getValue(), out);
        }
        out.append('}');
    }

    private static void write(Object value, StringBuilder out) {
        switch (value) {
            case null -> out.append("null");
            case String text -> writeString(text, out);
            case Long number -> out.append(number);
            case UUID id -> writeString(id.toString(), out);
            case Instant time -> writeString(TIME.format(time), out);
            case List<?> items -> {
                out.append('[');
                for (int i = 0; i < items.size(); i++) {
                    if (i > 0) {
                        out.append(',');
                    }
                    write(items.get(i), out);
                }
                out.append(']');
            }
            case JsonNode node -> writeNode(node, out);
            default -> throw new IllegalArgumentException("no canonical form for " + value.getClass().getName());
        }
    }

    private static void writeNode(JsonNode node, StringBuilder out) {
        if (node.isNull() || node.isMissingNode()) {
            out.append("null");
        } else if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>(BY_CODE_POINT);
            node.properties().forEach(property -> sorted.put(property.getKey(), property.getValue()));
            writeObject(sorted, out);
        } else if (node.isArray()) {
            write(List.copyOf(node.values()), out);
        } else if (node.isString()) {
            writeString(node.stringValue(), out);
        } else if (node.isBoolean()) {
            out.append(node.booleanValue());
        } else if (node.isIntegralNumber()) {
            out.append(node.bigIntegerValue());
        } else if (node.isNumber()) {
            out.append(plain(node));
        } else {
            throw new IllegalArgumentException("no canonical form for a " + node.getNodeType() + " node");
        }
    }

    /**
     * A fraction or exponent number, plainly. Refused (non-transient, so the record is quarantined): a
     * float, which would hash as the widened double but be stored as the float's shorter text; and a number
     * whose plain form Postgres numeric could not hold, so {@code 1e999999999} never becomes a billion digits.
     */
    private static String plain(JsonNode node) {
        if (node.isFloat()) {
            throw new IllegalArgumentException("no canonical form for a float node; read fractions as BigDecimal");
        }
        BigDecimal number = node.decimalValue().stripTrailingZeros();
        if (number.scale() > MAX_FRACTION_DIGITS || number.precision() - number.scale() > MAX_INTEGER_DIGITS) {
            throw new IllegalArgumentException("a number beyond what Postgres numeric holds");
        }
        return number.toPlainString();
    }

    private static void writeString(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
