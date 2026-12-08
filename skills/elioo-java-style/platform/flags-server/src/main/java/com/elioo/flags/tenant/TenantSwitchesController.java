package com.elioo.flags.tenant;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriUtils;

import com.elioo.flags.core.util.exception.AppException;
import com.elioo.flags.core.validation.ErrorCode;

/**
 * {@code /flags/tenant-switches}: the console page of one tenant's route overrides (T§5.7, form chain).
 * It lists every route flag with its global value and the tenant's override, and switches one off, on
 * or back to the global value. A change is audited as the signed-in user. A bad slug, an unknown
 * route or a value other than {@code true}, {@code false} or {@code clear} is 400.
 */
@Controller
public class TenantSwitchesController {

    static final String PAGE = "/flags/tenant-switches";
    private static final String ROUTE_PREFIX = "route.";
    private static final String CLEAR = "clear";

    private final FeatureStore features;
    private final TenantOverrides overrides;

    public TenantSwitchesController(FeatureStore features, TenantOverrides overrides) {
        this.features = features;
        this.overrides = overrides;
    }

    /** One route flag: its global value, the tenant's override (null: none) and the URL that changes it. */
    public record Row(String uid, boolean global, Boolean override, String action) {
    }

    @GetMapping(PAGE)
    public String page(@RequestParam(required = false) String tenant, Model model) {
        model.addAttribute("tenant", null);
        model.addAttribute("rows", List.of());
        if (tenant != null && !tenant.isBlank()) {
            requireSlug(tenant);
            Map<String, Boolean> own = overrides.get(tenant);
            Map<String, Feature> routes = new TreeMap<>();
            features.readAll().forEach((uid, feature) -> {
                if (uid.startsWith(ROUTE_PREFIX)) {
                    routes.put(uid, feature);
                }
            });
            List<Row> rows = routes.values().stream()
                    .map(feature -> new Row(feature.getUid(), feature.isEnable(), own.get(feature.getUid()),
                            PAGE + "/" + tenant + UriUtils.encodePath("/" + feature.getUid(), StandardCharsets.UTF_8)))
                    .toList();
            model.addAttribute("tenant", tenant);
            model.addAttribute("rows", rows);
        }
        return "tenants";
    }

    /** The route's uid is the rest of the path, which may hold slashes ({@code route.GET./api/x}). */
    @PostMapping(PAGE + "/{slug}/{*uid}")
    public String change(@PathVariable String slug, @PathVariable String uid, @RequestParam String value,
            RedirectAttributes redirect) {
        requireSlug(slug);
        String route = uid.startsWith("/") ? uid.substring(1) : uid;
        try {
            switch (value) {
                case "true", "false" -> overrides.set(slug, Map.of(route, Boolean.valueOf(value)));
                case CLEAR -> overrides.clear(slug, route);
                default -> throw new AppException(ErrorCode.FIELD_INVALID, "value: must be true, false or clear");
            }
        } catch (IllegalArgumentException refused) {
            throw new AppException(ErrorCode.FIELD_INVALID, refused.getMessage());
        }
        redirect.addAttribute("tenant", slug);
        return "redirect:" + PAGE;
    }

    private static void requireSlug(String slug) {
        if (!TenantOverrides.isSlug(slug)) {
            throw new AppException(ErrorCode.FIELD_INVALID, "tenant: must match [a-z][a-z0-9-]{1,30}");
        }
    }
}
