package com.elioo.audit.adapter.in.controller;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import com.elioo.audit.console.AuditSearch;
import com.elioo.audit.console.ConsoleActors;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.ConsoleScope;
import com.elioo.audit.console.CsvExport;
import com.elioo.audit.console.InvalidSearchException;
import com.elioo.audit.store.AuditQueries;
import com.elioo.audit.store.AuditRow;
import com.elioo.audit.store.KnownTenants;

import lombok.extern.slf4j.Slf4j;

/**
 * The console's audit tab (GUIDE §17): the search form and its results, with the before and after of every
 * change, and the CSV of the same search. Each search and each export is recorded as a console row
 * <em>before</em> any result is read, outside any transaction ({@link ConsoleAuditor#record} refuses one); if
 * the row cannot be written, the auditor gets no data.
 *
 * <p>With tenancy on, a search and an export read the user's tenant only ({@link ConsoleScope}); a user who asks for
 * another tenant's rows with the {@code tenant} parameter gets 403, and the tenant is in the self-audit row's query.
 * The row of a tenant's search or export is in that tenant's console stream ({@link ConsoleScope#rowTenant(String)}).
 *
 * <p>An export holds a pooled connection for as long as it streams (up to {@code AUDIT_EXPORT_TIMEOUT}), and the
 * pool is shared with ingest, so at most {@value #EXPORTS} stream at once; another is refused with 409, before
 * it is recorded, and the auditor tries again when one has finished.
 *
 * <p>A permit is given back exactly once, on every path: by the streaming body when it ends, and by
 * {@link ExportPermitInterceptor} when the request completes without the body having run (the async request
 * timed out first, the task executor refused the body, the client left). The release is stored on the request
 * under {@link #RELEASE_ATTRIBUTE} and ignores a second call.
 */
@Controller
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Slf4j
public class AuditSearchController {

    private static final String PAGE = "/audit";
    /** Exports streaming at once, at most: each holds one of the pool's connections. */
    static final int EXPORTS = 2;
    /** The request attribute holding an export's idempotent permit release ({@link Runnable}). */
    static final String RELEASE_ATTRIBUTE = AuditSearchController.class.getName() + ".exportRelease";

    private final ConsoleAuditor auditor;
    private final AuditQueries queries;
    private final Clock clock;
    private final Semaphore exports = new Semaphore(EXPORTS);

    private final boolean tenancy;
    private final KnownTenants known;

    public AuditSearchController(ConsoleAuditor auditor, AuditQueries queries, Clock clock) {
        this(auditor, queries, clock, false, KnownTenants.any());
    }

    /**
     * @param tenancy {@code elioo.audit.tenancy.enabled}: every search is scoped to the user's tenant ({@link ConsoleScope})
     * @param known   the tenants the platform-auditor may pick: one the service has never seen is an invalid field
     */
    @Autowired
    public AuditSearchController(ConsoleAuditor auditor, AuditQueries queries, Clock clock,
            @Value("${elioo.audit.tenancy.enabled:false}") boolean tenancy, KnownTenants known) {
        this.auditor = Objects.requireNonNull(auditor, "auditor");
        this.queries = Objects.requireNonNull(queries, "queries");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tenancy = tenancy;
        this.known = Objects.requireNonNull(known, "known");
    }

    @GetMapping("/")
    public String home() {
        return "redirect:" + PAGE;
    }

    @GetMapping(PAGE)
    public ModelAndView search(@RequestParam Map<String, String> params, Authentication authentication) {
        ModelAndView page = new ModelAndView("audit").addObject("form", params);
        AuditSearch search;
        try {
            search = AuditSearch.of(params, clock)
                    .withTenant(ConsoleScope.tenantFor(authentication, tenancy, params.get("tenant"), known));
        } catch (InvalidSearchException e) {
            page.setStatus(HttpStatus.BAD_REQUEST);
            return page.addObject("error", e.describe());
        }
        auditor.record(ConsoleAuditor.Action.SEARCH, ConsoleScope.rowTenant(search.tenant()),
                ConsoleActors.actor(authentication), ConsoleActors.roles(authentication), search.subjectId(),
                search.asQuery());
        List<AuditRow> rows = queries.search(search);
        log.debug("Console audit search: {} rows, page {}", rows.size(), search.page());
        page.addObject("rows", rows)
                .addObject("exportUrl", PageLinks.of(PAGE + "/export.csv", search.asQuery(), null));
        if (search.page() > 0) {
            page.addObject("previousUrl", PageLinks.of(PAGE, search.asQuery(), search.page() - 1));
        }
        if (rows.size() == AuditSearch.PAGE_SIZE) {
            page.addObject("nextUrl", PageLinks.of(PAGE, search.asQuery(), search.page() + 1));
        }
        return page;
    }

    /** The whole search as CSV, a row at a time as it is read; the page number is ignored. */
    @GetMapping(PAGE + "/export.csv")
    public ResponseEntity<StreamingResponseBody> export(@RequestParam Map<String, String> params,
            Authentication authentication, HttpServletRequest request) {
        AuditSearch search;
        try {
            search = AuditSearch.of(params, clock).withPage(0)
                    .withTenant(ConsoleScope.tenantFor(authentication, tenancy, params.get("tenant"), known));
        } catch (InvalidSearchException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.describe(), e);
        }
        Map<String, String> query = search.asQuery();
        if (!exports.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    EXPORTS + " exports are already running. Wait for one to finish, then try again.");
        }
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                exports.release();
            }
        };
        try {
            auditor.record(ConsoleAuditor.Action.EXPORT, ConsoleScope.rowTenant(search.tenant()),
                    ConsoleActors.actor(authentication), ConsoleActors.roles(authentication), search.subjectId(), query);
        } catch (RuntimeException e) {
            release.run();
            throw e;
        }
        request.setAttribute(RELEASE_ATTRIBUTE, release);
        AuditSearch exported = search;
        StreamingResponseBody body = out -> {
            try {
                Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                writer.write(CsvExport.headerRow(query, Instant.now(clock)));
                writer.write(CsvExport.columnRow());
                try {
                    queries.stream(exported, row -> {
                        try {
                            writer.write(CsvExport.row(row));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                }
                writer.flush();
            } finally {
                release.run();
            }
        };
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv; charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("audit-export.csv").build().toString())
                .body(body);
    }
}
