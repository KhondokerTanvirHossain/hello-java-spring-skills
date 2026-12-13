package com.elioo.tenants.console;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Controller;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

import com.elioo.tenants.api.TenantDetail;
import com.elioo.tenants.api.TenantDetails;
import com.elioo.tenants.api.TenantView;
import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;
import com.elioo.tenants.identity.Credentials;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepRow;
import com.elioo.tenants.lifecycle.StepState;
import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.tenant.NewTenantRequest;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantMode;
import com.elioo.tenants.tenant.TenantStatus;
import com.elioo.tenants.tenant.TenantStore;

/**
 * The registry's console (T§5.5, T§7): the tenants, one tenant with its steps, exports and history, a form for a new tenant,
 * and a button for each lifecycle action the tenant allows. Every action is a POST that goes through the same
 * {@link TenantChange} and {@link Credentials} as the API, as the signed-in user ({@code preferred_username}, else the
 * subject). A page after a change is a redirect (POST, redirect, GET); what the redirect says is a fixed word the page
 * turns into a sentence, never text of the request.
 *
 * <p>A credential or a temporary password is the one answer that is not a redirect: it is rendered in the POST's own
 * response, with {@code Cache-Control: no-store}, and is in no model that outlives it, no session, no flash attribute, no
 * log line and no history row.
 */
@Controller
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class ConsoleController {

    private static final Map<String, String> NOTICES = Map.of(
            "created", "The tenant was created; provisioning begins at the next look of the engine.",
            "retried", "The failed steps will run again.",
            "suspended", "The tenant is suspended.",
            "resumed", "The tenant is active again.",
            "offboarding", "The tenant is offboarding.",
            "handover", "The hand-over is recorded.",
            "export-skipped", "The export is skipped; the removal goes on without a hand-over.");

    private final TenantStore store;
    private final TenantChange change;
    private final TenantDetails details;
    private final StepStore steps;
    private final Credentials credentials;
    private final RegistryProperties settings;
    private final Clock clock;

    ConsoleController(TenantStore store, TenantChange change, TenantDetails details, StepStore steps, Credentials credentials,
            RegistryProperties settings, Clock clock) {
        this.store = store;
        this.change = change;
        this.details = details;
        this.steps = steps;
        this.credentials = credentials;
        this.settings = settings;
        this.clock = clock;
    }

    /** One tenant of the list: its record, and the step it is at. */
    record Row(TenantView tenant, String step, String state) {
    }

    /** What the page shows once: who and what the secret is for, and the secret. */
    record Secret(String what, String account, String value) {
    }

    /** One button's state on the detail page. */
    record Actions(boolean retry, boolean suspend, boolean resume, boolean offboard, boolean handover, boolean skipExport,
            boolean credential, boolean password) {
    }

    @GetMapping("/tenants")
    ModelAndView list(@RequestParam(required = false) String status) {
        TenantStatus wanted = null;
        if (status != null && !status.isBlank()) {
            try {
                wanted = TenantStatus.of(status);
            } catch (IllegalArgumentException e) {
                return listPage(null, HttpStatus.BAD_REQUEST, "status: not a tenant status");
            }
        }
        return listPage(wanted, HttpStatus.OK, null);
    }

    private ModelAndView listPage(TenantStatus wanted, HttpStatusCode code, String error) {
        List<Row> rows = new ArrayList<>();
        for (Tenant tenant : store.list(wanted)) {
            StepRow at = currentStep(steps.of(tenant.id()));
            rows.add(new Row(TenantView.of(tenant), at == null ? null : at.step(), at == null ? null : at.state().json()));
        }
        ModelAndView page = new ModelAndView("tenants");
        page.setStatus(code);
        page.addObject("rows", rows);
        page.addObject("statuses", Arrays.stream(TenantStatus.values()).map(TenantStatus::json).toList());
        page.addObject("selected", wanted == null ? "" : wanted.json());
        page.addObject("error", error);
        return page;
    }

    /** The step a tenant is at: the first open step of its offboarding, else of its provisioning; null when none is open. */
    private static StepRow currentStep(List<StepRow> rows) {
        for (Process process : new Process[] {Process.OFFBOARD, Process.PROVISION}) {
            for (StepRow row : rows) {
                if (row.process() == process && row.state() != StepState.DONE && row.state() != StepState.SKIPPED) {
                    return row;
                }
            }
        }
        return null;
    }

    @GetMapping("/tenants/new")
    ModelAndView form() {
        return formPage(new LinkedHashMap<>(), List.of(), Map.of(), HttpStatus.OK, null);
    }

    @PostMapping("/tenants")
    ModelAndView create(@RequestParam MultiValueMap<String, String> form, @AuthenticationPrincipal OidcUser who) {
        Map<String, String> values = new LinkedHashMap<>();
        form.forEach((name, all) -> values.put(name, all.isEmpty() || all.get(0) == null ? "" : all.get(0)));
        List<String> modes = form.getOrDefault("modes", List.of()).stream().filter(mode -> !mode.isBlank()).toList();
        List<String> problems = new ArrayList<>();
        NewTenantRequest request = request(values, modes, problems);
        problems.addAll(request.violations(settings));
        if (!problems.isEmpty()) {
            return formPage(values, modes, byField(problems), HttpStatus.BAD_REQUEST, null);
        }
        try {
            Tenant created = change.create(request.toTenant(settings, clock), Actors.of(who));
            return seeOther("/tenants/" + created.id() + "?notice=created");
        } catch (AppException e) {
            return formPage(values, modes, Map.of(), HttpStatus.valueOf(e.getHttpStatus()), text(e));
        }
    }

    private ModelAndView formPage(Map<String, String> values, List<String> modes, Map<String, List<String>> errors,
            HttpStatusCode code, String error) {
        ModelAndView page = new ModelAndView("new");
        page.setStatus(code);
        page.addObject("values", values);
        page.addObject("selectedModes", modes);
        page.addObject("errors", errors);
        page.addObject("error", error);
        page.addObject("contexts", new TreeMap<>(settings.contexts()));
        page.addObject("databases", settings.databases().keySet().stream().sorted().toList());
        return page;
    }

    /**
     * The request the form describes; a number that is not one, or a yes/no that is neither, is a problem of its field, and
     * the field is left out.
     */
    private NewTenantRequest request(Map<String, String> values, List<String> modes, List<String> problems) {
        Map<String, String> placements = new LinkedHashMap<>();
        settings.contexts().keySet().forEach(context -> {
            String database = text(values, "placement." + context);
            if (database != null) {
                placements.put(context, database);
            }
        });
        Integer rate = number(values, "requestsPerSecond", "requestsPerSecond", problems);
        Integer grace = number(values, "graceDays", "offboarding.graceDays", problems);
        Integer retention = number(values, "dataRetentionDays", "offboarding.dataRetentionDays", problems);
        Boolean exportRequired = yesOrNo(values, "exportRequired", "offboarding.exportRequired", problems);
        String auditRetention = text(values, "auditRetention");
        NewTenantRequest.Offboarding offboarding = exportRequired == null && grace == null && retention == null
                && auditRetention == null ? null
                : new NewTenantRequest.Offboarding(exportRequired, grace, retention, auditRetention);
        String adminName = text(values, "firstAdminUsername");
        String adminEmail = text(values, "firstAdminEmail");
        String auth = text(values, "apiClientAuth");
        String jwks = text(values, "apiClientJwksUrl");
        return new NewTenantRequest(text(values, "id"), text(values, "name"), modes, hosts(values.get("hosts")),
                placements.isEmpty() ? null : placements, text(values, "plan"), offboarding, rate,
                adminName == null && adminEmail == null ? null : new Tenant.FirstAdmin(adminName, adminEmail),
                auth == null && jwks == null ? null : new Tenant.ApiClient(auth, jwks));
    }

    private static String text(Map<String, String> values, String name) {
        String value = values.get(name);
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static Integer number(Map<String, String> values, String name, String field, List<String> problems) {
        String value = text(values, name);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            problems.add(field + ": must be a whole number");
            return null;
        }
    }

    /** {@code true} or {@code false}; anything else is a problem of its field, never a silent "no". */
    private static Boolean yesOrNo(Map<String, String> values, String name, String field, List<String> problems) {
        String value = text(values, name);
        if (value == null) {
            return null;
        }
        if (!"true".equals(value) && !"false".equals(value)) {
            problems.add(field + ": must be true or false");
            return null;
        }
        return Boolean.valueOf(value);
    }

    private static List<String> hosts(String lines) {
        if (lines == null || lines.isBlank()) {
            return List.of();
        }
        return Arrays.stream(lines.split("[\\s,]+")).filter(host -> !host.isBlank()).toList();
    }

    /** {@code "<field>: <rule>"} lines as rules by field, in the order met. */
    private static Map<String, List<String>> byField(List<String> problems) {
        Map<String, List<String>> byField = new LinkedHashMap<>();
        for (String problem : problems) {
            int colon = problem.indexOf(':');
            String field = colon < 0 ? "form" : problem.substring(0, colon);
            String rule = colon < 0 ? problem : problem.substring(colon + 1).strip();
            byField.computeIfAbsent(field, key -> new ArrayList<>()).add(rule);
        }
        return byField;
    }

    @GetMapping("/tenants/{id}")
    ModelAndView detail(@PathVariable String id, @RequestParam(required = false) String notice) {
        return detailPage(id, HttpStatus.OK, notice == null ? null : NOTICES.get(notice), null, null);
    }

    @PostMapping("/tenants/{id}/retry")
    ModelAndView retry(@PathVariable String id, @AuthenticationPrincipal OidcUser who) {
        return act(id, "retried", () -> change.retry(id, Actors.of(who)));
    }

    @PostMapping("/tenants/{id}/suspend")
    ModelAndView suspend(@PathVariable String id, @RequestParam(required = false) String reason, @AuthenticationPrincipal OidcUser who) {
        return act(id, "suspended", () -> change.suspend(id, reason, Actors.of(who)));
    }

    @PostMapping("/tenants/{id}/resume")
    ModelAndView resume(@PathVariable String id, @AuthenticationPrincipal OidcUser who) {
        return act(id, "resumed", () -> change.resume(id, Actors.of(who)));
    }

    /** Offboarding cannot be undone: the tenant's id must be typed. */
    @PostMapping("/tenants/{id}/offboard")
    ModelAndView offboard(@PathVariable String id, @RequestParam(required = false) String confirm, @AuthenticationPrincipal OidcUser who) {
        if (!id.equals(confirm == null ? null : confirm.strip())) {
            return detailPage(id, HttpStatus.BAD_REQUEST, null, "confirm: type the tenant's id to offboard it", null);
        }
        return act(id, "offboarding", () -> change.offboard(id, Actors.of(who)));
    }

    @PostMapping("/tenants/{id}/handover")
    ModelAndView handover(@PathVariable String id, @RequestParam(required = false) String note, @AuthenticationPrincipal OidcUser who) {
        String kept = note == null || note.isBlank() ? null : note.strip();
        return act(id, "handover", () -> change.handOver(id, kept, Actors.of(who)));
    }

    /** Gives up on a failed export, with the reason typed (1 to 500 characters). */
    @PostMapping("/tenants/{id}/export/skip")
    ModelAndView skipExport(@PathVariable String id, @RequestParam(required = false) String reason, @AuthenticationPrincipal OidcUser who) {
        String kept = reason == null ? null : reason.strip();
        return act(id, "export-skipped", () -> change.skipExport(id, kept, Actors.of(who)));
    }

    /** A new API client secret, shown in this answer only. */
    @PostMapping("/tenants/{id}/credential")
    ModelAndView credential(@PathVariable String id, HttpServletResponse response, @AuthenticationPrincipal OidcUser who) {
        try {
            String secret = credentials.issueApiClientSecret(id, Actors.of(who));
            return shownOnce(id, response, new Secret("The API client's new secret", "api-" + id, secret));
        } catch (AppException e) {
            return failed(id, e);
        }
    }

    /** A new temporary password for the first admin, shown in this answer only. */
    @PostMapping("/tenants/{id}/first-admin/password")
    ModelAndView password(@PathVariable String id, HttpServletResponse response, @AuthenticationPrincipal OidcUser who) {
        try {
            String password = credentials.resetFirstAdminPassword(id, Actors.of(who));
            return shownOnce(id, response, new Secret("The first admin's temporary password", credentials.firstAdminUsername(id), password));
        } catch (AppException e) {
            return failed(id, e);
        }
    }

    private ModelAndView shownOnce(String id, HttpServletResponse response, Secret secret) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        return detailPage(id, HttpStatus.OK, null, null, secret);
    }

    private ModelAndView act(String id, String notice, Runnable action) {
        try {
            action.run();
            return seeOther("/tenants/" + id + "?notice=" + notice);
        } catch (AppException e) {
            return failed(id, e);
        }
    }

    /** What the page says about a refusal: the details the code wrote, else the catalogue's fixed text. */
    private static String text(AppException e) {
        ErrorCode errorCode = e.getErrorCode();
        return e.getDetails() != null ? e.getDetails() : errorCode.getMessage();
    }

    private ModelAndView failed(String id, AppException e) {
        return detailPage(id, HttpStatus.valueOf(e.getHttpStatus()), null, text(e), null);
    }

    private ModelAndView detailPage(String id, HttpStatusCode code, String notice, String error, Secret secret) {
        TenantDetail detail;
        Tenant tenant;
        try {
            detail = details.of(id);
            tenant = store.get(id);
        } catch (AppException e) {
            return listPage(null, HttpStatus.valueOf(e.getHttpStatus()), text(e));
        }
        ModelAndView page = new ModelAndView("tenant");
        page.setStatus(code);
        page.addObject("detail", detail);
        page.addObject("tenant", detail.tenant());
        page.addObject("actions", actions(tenant, detail));
        page.addObject("firstAdmin", tenant.firstAdmin());
        page.addObject("notice", notice);
        page.addObject("error", error);
        page.addObject("secret", secret);
        return page;
    }

    /** The buttons the tenant allows now; the service still decides, and answers 409 when it differs. */
    private static Actions actions(Tenant tenant, TenantDetail detail) {
        TenantStatus status = tenant.status();
        boolean live = status != TenantStatus.OFFBOARDING && status != TenantStatus.REMOVED;
        boolean failedStep = detail.steps().stream().anyMatch(step -> step.state().equals(StepState.FAILED.json()));
        boolean handover = detail.steps().stream().anyMatch(step -> step.process().equals(Process.OFFBOARD.json())
                && step.step().equals("handover") && step.state().equals(StepState.WAITING.json()));
        boolean exportFailed = detail.steps().stream().anyMatch(step -> step.process().equals(Process.OFFBOARD.json())
                && step.step().equals("export") && step.state().equals(StepState.FAILED.json()));
        boolean seeded = detail.steps().stream().anyMatch(step -> step.process().equals(Process.PROVISION.json())
                && step.step().equals("seed-admin") && step.state().equals(StepState.DONE.json()));
        boolean apiClient = tenant.modes().contains(TenantMode.API_CLIENT) && tenant.apiClient() != null
                && "client-secret".equals(tenant.apiClient().auth()) && !tenant.identity().clientIds().isEmpty();
        return new Actions(failedStep, status == TenantStatus.ACTIVE, status == TenantStatus.SUSPENDED,
                status == TenantStatus.PROVISIONING || status == TenantStatus.ACTIVE || status == TenantStatus.SUSPENDED, handover,
                exportFailed, live && apiClient, live && seeded && tenant.firstAdmin() != null);
    }

    private static ModelAndView seeOther(String url) {
        RedirectView view = new RedirectView(url, true);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        view.setExposeModelAttributes(false);
        return new ModelAndView(view);
    }
}
