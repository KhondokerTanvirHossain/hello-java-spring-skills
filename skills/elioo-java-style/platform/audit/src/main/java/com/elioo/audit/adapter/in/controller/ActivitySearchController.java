package com.elioo.audit.adapter.in.controller;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

import com.elioo.audit.console.ActivitySearch;
import com.elioo.audit.console.ConsoleActors;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.ConsoleScope;
import com.elioo.audit.console.InvalidSearchException;
import com.elioo.audit.store.ActivityQueries;
import com.elioo.audit.store.ActivityRow;
import com.elioo.audit.store.KnownTenants;

/**
 * The console's activity tab (GUIDE §17): who used the system, from where, and what they did, by user,
 * address and time. A search is recorded as a console row before any result is read, as the audit tab's is.
 */
@Controller
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ActivitySearchController {

    private static final String PAGE = "/activity";

    private final ConsoleAuditor auditor;
    private final ActivityQueries queries;
    private final Clock clock;

    private final boolean tenancy;
    private final KnownTenants known;

    public ActivitySearchController(ConsoleAuditor auditor, ActivityQueries queries, Clock clock) {
        this(auditor, queries, clock, false, KnownTenants.any());
    }

    /**
     * @param tenancy {@code elioo.audit.tenancy.enabled}: every search is scoped to the user's tenant ({@link ConsoleScope})
     * @param known   the tenants the platform-auditor may pick: one the service has never seen is an invalid field
     */
    @Autowired
    public ActivitySearchController(ConsoleAuditor auditor, ActivityQueries queries, Clock clock,
            @Value("${elioo.audit.tenancy.enabled:false}") boolean tenancy, KnownTenants known) {
        this.auditor = Objects.requireNonNull(auditor, "auditor");
        this.queries = Objects.requireNonNull(queries, "queries");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tenancy = tenancy;
        this.known = Objects.requireNonNull(known, "known");
    }

    @GetMapping(PAGE)
    public ModelAndView search(@RequestParam Map<String, String> params, Authentication authentication) {
        ModelAndView page = new ModelAndView("activity").addObject("form", params);
        ActivitySearch search;
        try {
            search = ActivitySearch.of(params, clock)
                    .withTenant(ConsoleScope.tenantFor(authentication, tenancy, params.get("tenant"), known));
        } catch (InvalidSearchException e) {
            page.setStatus(HttpStatus.BAD_REQUEST);
            return page.addObject("error", e.describe());
        }
        auditor.record(ConsoleAuditor.Action.SEARCH, ConsoleScope.rowTenant(search.tenant()),
                ConsoleActors.actor(authentication), ConsoleActors.roles(authentication), null, search.asQuery());
        List<ActivityRow> rows = queries.search(search);
        page.addObject("rows", rows);
        if (search.page() > 0) {
            page.addObject("previousUrl", PageLinks.of(PAGE, search.asQuery(), search.page() - 1));
        }
        if (rows.size() == ActivitySearch.PAGE_SIZE) {
            page.addObject("nextUrl", PageLinks.of(PAGE, search.asQuery(), search.page() + 1));
        }
        return page;
    }
}
