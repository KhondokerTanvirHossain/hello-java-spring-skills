package com.elioo.audit.adapter.in.controller;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.console.ConsoleActors;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.ConsoleScope;
import com.elioo.audit.console.InvalidSearchException;
import com.elioo.audit.store.KnownTenants;

import lombok.extern.slf4j.Slf4j;

/**
 * The console's verify page (GUIDE §17): every stream's hash chain against the database and the signed
 * digests, or the streams that hold rows about one entity. Synchronous: the answer is the verifier's own
 * result, and the request is held open for that work and nothing more. A verification of every stream reads
 * every row and every digest ever written, so only one runs at a time; a second asks the auditor to wait,
 * rather than take a second share of the connection pool. An entity's verification reads every digest too, and
 * every stream holding a row about it whole, so {@value #ENTITY_VERIFIES} run at a time, and one more is asked to wait
 * the same way: together at most three of the pool's connections. The attempt is recorded before the verifier runs;
 * a verification asked to wait is not recorded.
 *
 * <p>With tenancy on, an entity's verification reads one tenant's rows, as a search does: a tenant user's own, or the one
 * the platform-auditor picks (a tenant the service knows, or {@code -} for the rows of none), and its row is that
 * tenant's. The platform-auditor's verification of every stream is the platform's own, in {@code console}.
 */
@Controller
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Slf4j
public class VerifyController {

    private static final Pattern TYPE_NAME = Pattern.compile("[A-Za-z0-9_.:-]{1,80}");
    /** Entity verifications that may run at once, each holding a pooled connection for as long as a stream's walk. */
    static final int ENTITY_VERIFIES = 2;

    private final ConsoleAuditor auditor;
    private final ChainVerifier verifier;
    private final Semaphore everyStream = new Semaphore(1);
    private final Semaphore entities = new Semaphore(ENTITY_VERIFIES);
    private final boolean tenancy;
    private final KnownTenants known;

    public VerifyController(ConsoleAuditor auditor, ChainVerifier verifier) {
        this(auditor, verifier, false, KnownTenants.any());
    }

    /**
     * @param tenancy {@code elioo.audit.tenancy.enabled}: a user who is not platform-wide verifies the streams of their own
     *                tenant only (of no tenant: the streams of none), as every other page reads their rows only
     * @param known   the tenants the platform-auditor may pick for an entity: one the service has never seen is refused
     */
    @Autowired
    public VerifyController(ConsoleAuditor auditor, ChainVerifier verifier,
            @Value("${elioo.audit.tenancy.enabled:false}") boolean tenancy, KnownTenants known) {
        this.tenancy = tenancy;
        this.auditor = Objects.requireNonNull(auditor, "auditor");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.known = Objects.requireNonNull(known, "known");
    }

    /**
     * What the page shows of one verification.
     *
     * @param found false when an entity's verification found nothing to report: no stream holding a row about it and no
     *              rejected digest. Nothing was checked, so nothing is reported intact. A rejected digest is a finding of
     *              its own (a stream of no rows with {@code DIGEST_SIGNATURE_INVALID}), so an entity no row is about
     *              shows BROKEN while a digest file is rejected
     */
    public record Outcome(boolean intact, boolean found, Instant checkedAt, List<VerificationReport.StreamResult> streams,
            long rowsChecked, long millis) {

        /**
         * The page's verdict: INTACT, BROKEN, NO ROWS FOUND, or, when no stream has a problem but some were removed with
         * their tenant, NO PROBLEM, n REMOVED: a removed stream is never called intact.
         */
        public String result() {
            if (!found) {
                return "NO ROWS FOUND";
            }
            if (!intact) {
                return "BROKEN";
            }
            long removed = streams.stream().filter(VerificationReport.StreamResult::removed).count();
            return removed == 0 ? "INTACT" : "NO PROBLEM, " + removed + " REMOVED";
        }
    }

    @GetMapping("/verify")
    public String form() {
        return "verify";
    }

    /**
     * @param entityType with {@code entityId}: only the streams holding rows about that entity; neither: every stream
     * @param tenant     for an entity, the platform-auditor's pick (required of them with tenancy on); a tenant user's
     *                   own, or none, as on search
     */
    @PostMapping("/verify")
    public ModelAndView verify(@RequestParam(required = false) String entityType,
            @RequestParam(required = false) String entityId, @RequestParam(required = false) String tenant,
            Authentication authentication) {
        ModelAndView page = new ModelAndView("verify");
        boolean hasType = entityType != null && !entityType.isBlank();
        boolean hasId = entityId != null && !entityId.isBlank();
        if (hasType != hasId) {
            return refused(page, HttpStatus.BAD_REQUEST, "Give both an entity type and an entity id, or neither.");
        }
        UUID id = null;
        if (hasId) {
            try {
                id = UUID.fromString(entityId.strip());
            } catch (IllegalArgumentException e) {
                return refused(page, HttpStatus.BAD_REQUEST, "Invalid fields: entityId");
            }
            if (!TYPE_NAME.matcher(entityType.strip()).matches()) {
                return refused(page, HttpStatus.BAD_REQUEST, "Invalid fields: entityType");
            }
        }
        boolean all = !hasId;
        ConsoleScope scope = ConsoleScope.of(authentication, tenancy);
        String own = tenancy && !scope.platform() ? scope.tenantId() : null;
        // The tenant whose rows are verified: the user's own for every stream; for an entity, as a search reads.
        String read = own;
        if (!all) {
            try {
                read = ConsoleScope.tenantFor(authentication, tenancy, tenant, known);
            } catch (InvalidSearchException e) {
                return refused(page, HttpStatus.BAD_REQUEST, e.describe());
            }
        }
        if (all && !everyStream.tryAcquire()) {
            return refused(page, HttpStatus.CONFLICT,
                    "A verification of every stream is already running. Wait for it to finish, then try again.");
        }
        if (!all && !entities.tryAcquire()) {
            return refused(page, HttpStatus.CONFLICT, "Entity verifications are already running. Wait for one to"
                    + " finish, then try again.");
        }
        try {
            Map<String, String> query = new LinkedHashMap<>();
            // A tenant's or an untenanted auditor's verify covers their own streams only, and the row says which.
            String scopeName = !all ? "entity" : own == null ? "all"
                    : ChainVerifier.NO_TENANT.equals(own) ? "untenanted" : "tenant";
            query.put("scope", scopeName);
            if (read != null) {
                query.put("tenant", read);
            }
            if (!all) {
                query.put("entityType", entityType.strip());
                query.put("entityId", id.toString());
            }
            // A verify of one tenant's rows is in that tenant's console stream; the platform's and the untenanted in console.
            auditor.record(ConsoleAuditor.Action.VERIFY, ConsoleScope.rowTenant(read), ConsoleActors.actor(authentication),
                    ConsoleActors.roles(authentication), null, query);
            long started = System.nanoTime();
            VerificationReport report = report(all, read, entityType, id);
            long millis = (System.nanoTime() - started) / 1_000_000;
            long rows = report.streams().stream().mapToLong(VerificationReport.StreamResult::rowsChecked).sum();
            log.info("Console verify of {}: {} streams, {} rows, intact {}, {} ms", query.get("scope"),
                    report.streams().size(), rows, report.intact(), millis);
            boolean found = all || !report.streams().isEmpty();
            return page.addObject("outcome",
                    new Outcome(report.intact(), found, report.checkedAt(), report.streams(), rows, millis));
        } finally {
            (all ? everyStream : entities).release();
        }
    }

    /** The whole verification for a user who reads everything; for one who reads a tenant's rows, that tenant's streams only. */
    private VerificationReport report(boolean all, String tenant, String entityType, UUID id) {
        if (all) {
            if (tenant == null) {
                return verifier.verifyAll();
            }
            return ChainVerifier.NO_TENANT.equals(tenant) ? verifier.verifyUntenanted() : verifier.verifyTenant(tenant);
        }
        return verifier.verifyEntity(entityType.strip(), id, tenant);
    }

    private static ModelAndView refused(ModelAndView page, HttpStatus status, String message) {
        page.setStatus(status);
        return page.addObject("error", message);
    }
}
