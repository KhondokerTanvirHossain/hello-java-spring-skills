package com.elioo.audit.console;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.elioo.audit.store.ActivityRow;
import com.elioo.audit.store.AuditRow;
import com.elioo.audit.store.ChangeLine;

import tools.jackson.databind.JsonNode;

/**
 * The audit tab's CSV (GUIDE §17): UTF-8; first row {@code # query: <params>; exported at <ISO-8601 UTC>}, then
 * the column row, then one row per event, each ending CRLF (RFC 4180). A cell is written in two steps, in this
 * order: a cell a spreadsheet would read as a formula (starting {@code =}, {@code +}, {@code -}, {@code @}, a
 * tab or a carriage return) gets a leading {@code '}, so an auditor opening the file never runs what a user
 * typed into a reason; then it is quoted if it holds a comma, a quote or a line break.
 */
public final class CsvExport {

    private static final String EOL = "\r\n";
    private static final List<String> COLUMNS = List.of("occurred_at", "stream", "seq", "audit_id", "service",
            "service_version", "entity_type", "entity_id", "subject_id", "action", "actor", "actor_type",
            "actor_roles", "trace_id", "client_request_id", "purpose", "changes");

    private static final List<String> ACTIVITY_COLUMNS = List.of("occurred_at", "id", "user_id", "method", "route",
            "status", "duration_ms", "trace_id", "client_ip", "app_version", "platform", "gateway_instance");

    private CsvExport() {
    }

    /** {@code # query: a=1&b=2; exported at 2026-12-06T10:00:00Z}, as one cell. */
    public static String headerRow(Map<String, String> query, Instant exportedAt) {
        String params = query.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining("&"));
        return cell("# query: " + params + "; exported at " + exportedAt) + EOL;
    }

    public static String columnRow() {
        return String.join(",", COLUMNS) + EOL;
    }

    /** The column row of the activity records (the tenant export). */
    public static String activityColumnRow() {
        return String.join(",", ACTIVITY_COLUMNS) + EOL;
    }

    public static String activityRow(ActivityRow row) {
        List<String> cells = List.of(row.occurredAt().toString(), text(row.id()), nullToEmpty(row.userId()),
                row.method(), row.route(), Integer.toString(row.status()), Integer.toString(row.durationMs()),
                nullToEmpty(row.traceId()), nullToEmpty(row.clientIp()), nullToEmpty(row.appVersion()),
                nullToEmpty(row.platform()), nullToEmpty(row.gatewayInstance()));
        return cells.stream().map(CsvExport::cell).collect(Collectors.joining(",")) + EOL;
    }

    public static String row(AuditRow row) {
        List<String> cells = List.of(row.occurredAt().toString(), row.stream(), Long.toString(row.seq()),
                text(row.auditId()), row.service(), row.serviceVersion(), row.entityType(), text(row.entityId()),
                text(row.subjectId()), row.action(), row.actor(), row.actorType(),
                String.join(";", row.actorRoles()), nullToEmpty(row.traceId()), nullToEmpty(row.clientRequestId()),
                nullToEmpty(row.purpose()), flattenChanges(row.changes()));
        return cells.stream().map(CsvExport::cell).collect(Collectors.joining(",")) + EOL;
    }

    /** {@code status: REQUESTED → CONFIRMED; reason: null → late}: each field's before and after, joined by {@code ; }. */
    public static String flattenChanges(JsonNode changes) {
        return ChangeLine.of(changes).stream()
                .map(line -> line.field() + ": " + line.before() + " → " + line.after())
                .collect(Collectors.joining("; "));
    }

    /** One cell, neutralised and then quoted. */
    static String cell(String value) {
        if (value == null) {
            return "";
        }
        String safe = startsLikeFormula(value) ? "'" + value : value;
        if (safe.indexOf(',') >= 0 || safe.indexOf('"') >= 0 || safe.indexOf('\n') >= 0 || safe.indexOf('\r') >= 0) {
            return '"' + safe.replace("\"", "\"\"") + '"';
        }
        return safe;
    }

    private static boolean startsLikeFormula(String value) {
        if (value.isEmpty()) {
            return false;
        }
        return switch (value.charAt(0)) {
            case '=', '+', '-', '@', '\t', '\r' -> true;
            default -> false;
        };
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
