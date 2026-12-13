package com.elioo.audit.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.RunMode;
import com.elioo.audit.UsageException;
import com.elioo.audit.console.AuditSearch;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.CsvExport;
import com.elioo.audit.console.InvalidSearchException;
import com.elioo.audit.store.AuditQueries;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The export run mode (GUIDE §17), for a system without the console: {@code
 * --elioo.audit.export=subject:<uuid>|entity:<type>:<uuid>|actor:<id>}, optionally {@code --elioo.audit.from} and
 * {@code --elioo.audit.to} (the console's search rules: without a from, the last 30 days), {@code
 * --elioo.audit.out=<file>} (default {@code ./audit-export-<yyyyMMdd'T'HHmmss'Z'>.csv}) and the required {@code
 * --elioo.audit.operator}. It writes the same CSV as the console. The export is recorded in the {@code console}
 * stream, with the operator as actor, before the file is produced; if that row cannot be written the run fails
 * (exit 1) and writes no file. The file is written to a temporary one and moved into place, so a failed run
 * leaves no partial export. Exit 0 done, 1 failed, 2 usage error. The log names ids and counts, never a row.
 *
 * <p>The run reads every tenant's rows, so no one tenant's stream can hold its row: it is the platform's own, in
 * {@code console}, and keeps the subject, entity or actor it exported, for it is the only record of what left the
 * system. {@code console} is read by the platform realm's auditors only, never by a tenant's.
 */
@Component
@ConditionalOnProperty(name = AuditApplication.RUN_MODE_PROPERTY, havingValue = "EXPORT")
@RequiredArgsConstructor
@Slf4j
class ExportRun implements RunModeRunner {

    private static final String EXPORT = "elioo.audit.export";
    private static final String FROM = "elioo.audit.from";
    private static final String TO = "elioo.audit.to";
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private final AuditQueries queries;
    private final ConsoleAuditor auditor;
    private final Clock clock;

    @Override
    public RunMode mode() {
        return RunMode.EXPORT;
    }

    @Override
    public int run(ApplicationArguments arguments) throws IOException {
        String operator;
        AuditSearch search;
        Path target;
        try {
            operator = RunOptions.operator(arguments);
            search = search(arguments);
            String out = RunOptions.single(arguments, RunOptions.OUT);
            Instant now = clock.instant();
            target = RunOptions.target(out != null ? out : "./audit-export-" + FILE_STAMP.format(now) + ".csv");
        } catch (UsageException e) {
            log.error("Usage error: {}", e.describe());
            return AuditApplication.USAGE_ERROR;
        }
        // The row first, outside any transaction (ConsoleAuditor refuses one): no row, no file.
        auditor.record(ConsoleAuditor.Action.EXPORT, operator, List.of(), search.subjectId(), search.asQuery());

        AtomicLong rows = new AtomicLong();
        RunOptions.writeAtomically(target, writer -> {
            writer.write(CsvExport.headerRow(search.asQuery(), clock.instant()));
            writer.write(CsvExport.columnRow());
            try {
                queries.stream(search, row -> {
                    try {
                        writer.write(CsvExport.row(row));
                        rows.incrementAndGet();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
        });
        log.info("Export written: {} rows to {}", rows.get(), target);
        return 0;
    }

    /** {@code subject:<uuid>}, {@code entity:<type>:<uuid>} or {@code actor:<id>}, within {@code from} and {@code to}. */
    private AuditSearch search(ApplicationArguments arguments) {
        String what = RunOptions.single(arguments, EXPORT);
        Map<String, String> params = new LinkedHashMap<>();
        int colon = what == null ? -1 : what.indexOf(':');
        String kind = colon < 0 ? "" : what.substring(0, colon);
        String rest = colon < 0 ? "" : what.substring(colon + 1);
        switch (kind) {
            case "subject" -> params.put("subjectId", rest);
            case "actor" -> params.put("actor", rest);
            case "entity" -> {
                int last = rest.lastIndexOf(':');
                if (last <= 0) {
                    throw new UsageException("--" + EXPORT + " entity needs entity:<type>:<uuid>");
                }
                params.put("entityType", rest.substring(0, last));
                params.put("entityId", rest.substring(last + 1));
            }
            default -> throw new UsageException("--" + EXPORT + " must be subject:<uuid>, entity:<type>:<uuid> or actor:<id>");
        }
        putIfGiven(params, "from", RunOptions.single(arguments, FROM));
        putIfGiven(params, "to", RunOptions.single(arguments, TO));
        try {
            return AuditSearch.of(params, clock);
        } catch (InvalidSearchException e) {
            throw new UsageException("Invalid arguments: " + e.fields().stream().map(ExportRun::argumentOf)
                    .distinct().collect(Collectors.joining(", ")));
        }
    }

    private static String argumentOf(String field) {
        return switch (field) {
            case "from" -> "--" + FROM;
            case "to" -> "--" + TO;
            default -> "--" + EXPORT;
        };
    }

    private static void putIfGiven(Map<String, String> params, String name, String value) {
        if (value != null) {
            params.put(name, value);
        }
    }
}
