package com.elioo.tenants.tenant;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;

/**
 * The request that creates a tenant (T§5.5). {@link #violations} lists every rule it breaks, each as
 * {@code "<field>: <rule>"} and never with a value from the request, so a message can be shown and logged as it is.
 * {@link #toTenant} turns a request without violations into a provisioning tenant.
 *
 * @param id                the slug
 * @param name              the display name
 * @param modes             {@code realm}, {@code organization}, {@code api-client}; never realm with organization
 * @param hosts             more hosts, only with realm; {@code <id>.<baseDomain>} is always added first
 * @param placements        per context, the database alias; a missing context takes its default database
 * @param plan              free text; {@code standard} when absent
 * @param offboarding       what happens when it leaves; the defaults when absent
 * @param requestsPerSecond its rate limit; the registry's default when absent
 * @param firstAdmin        required with realm or organization, refused otherwise
 * @param apiClient         only with api-client
 */
public record NewTenantRequest(String id, String name, List<String> modes, List<String> hosts,
        Map<String, String> placements, String plan, Offboarding offboarding, Integer requestsPerSecond,
        Tenant.FirstAdmin firstAdmin, Tenant.ApiClient apiClient) {

    private static final String DEFAULT_PLAN = "standard";
    private static final int PLAN_MAX = 100;
    private static final int NAME_MAX = 200;
    private static final int DAYS_MAX = 3650;
    private static final int RATE_MAX = 100_000;
    private static final Pattern USERNAME = Pattern.compile("^[a-z0-9._@-]{3,100}$");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final int EMAIL_MAX = 254;
    private static final String CLIENT_SECRET = "client-secret";
    private static final String PRIVATE_KEY_JWT = "private-key-jwt";

    /**
     * @param exportRequired    default true
     * @param graceDays         0 to 3650, default 90
     * @param dataRetentionDays 0 to 3650, default 0
     * @param auditRetention    {@code with-data} or a period such as {@code P2Y}, default {@code with-data}
     */
    public record Offboarding(Boolean exportRequired, Integer graceDays, Integer dataRetentionDays,
            String auditRetention) {
    }

    /** Every rule the request breaks; empty when it breaks none. */
    public List<String> violations(RegistryProperties settings) {
        List<String> found = new ArrayList<>();
        if (!Slug.valid(id)) {
            found.add("id: must be a slug (a-z, 0-9, single hyphens, 2 to 31 characters, starting with a letter)");
        }
        if (name == null || name.isEmpty() || name.length() > NAME_MAX) {
            found.add("name: must be 1 to 200 characters");
        }
        Set<TenantMode> known = checkModes(found);
        checkHosts(found, known);
        checkPlacements(settings, found);
        checkFirstAdmin(found, known);
        checkApiClient(found, known);
        checkOffboarding(offboarding, found);
        if (requestsPerSecond != null && (requestsPerSecond < 1 || requestsPerSecond > RATE_MAX)) {
            found.add("requestsPerSecond: must be 1 to 100000");
        }
        if (plan != null && plan.length() > PLAN_MAX) {
            found.add("plan: at most 100 characters");
        }
        return found;
    }

    /** The known modes of the request; a violation for each rule about the list itself. */
    private Set<TenantMode> checkModes(List<String> found) {
        Set<TenantMode> parsed = EnumSet.noneOf(TenantMode.class);
        if (modes == null || modes.isEmpty()) {
            found.add("modes: at least one is required");
            return parsed;
        }
        boolean unknown = false;
        for (String mode : modes) {
            try {
                parsed.add(TenantMode.of(mode));
            } catch (IllegalArgumentException e) {
                unknown = true;
            }
        }
        if (unknown) {
            found.add("modes: one is not a known mode");
        }
        if (new HashSet<>(modes).size() != modes.size()) {
            found.add("modes: must be distinct");
        }
        if (parsed.contains(TenantMode.REALM) && parsed.contains(TenantMode.ORGANIZATION)) {
            found.add("modes: realm and organization exclude each other");
        }
        return parsed;
    }

    private void checkHosts(List<String> found, Set<TenantMode> known) {
        if (hosts == null || hosts.isEmpty()) {
            return;
        }
        if (!known.contains(TenantMode.REALM)) {
            found.add("hosts: only with the realm mode");
        }
        boolean invalid = false;
        boolean tooLong = false;
        Set<String> seen = new HashSet<>();
        boolean duplicate = false;
        for (String raw : hosts) {
            String host = Hosts.normalize(raw);
            if (host != null && host.length() > Hosts.MAX_LENGTH) {
                tooLong = true;
            } else if (!Hosts.valid(host)) {
                invalid = true;
            }
            if (host != null && !seen.add(host)) {
                duplicate = true;
            }
        }
        if (invalid) {
            found.add("hosts: one is not a valid host name");
        }
        if (tooLong) {
            found.add("hosts: at most 253 characters each");
        }
        if (duplicate) {
            found.add("hosts: must be distinct");
        }
    }

    private void checkPlacements(RegistryProperties settings, List<String> found) {
        if (placements != null) {
            boolean unknownContext = false;
            boolean unknownDatabase = false;
            for (Map.Entry<String, String> placement : placements.entrySet()) {
                if (!settings.contexts().containsKey(placement.getKey())) {
                    unknownContext = true;
                } else if (!settings.databases().containsKey(placement.getValue())) {
                    unknownDatabase = true;
                }
            }
            if (unknownContext) {
                found.add("placements: one is not a known context");
            }
            if (unknownDatabase) {
                found.add("placements: one is not a known database");
            }
        }
        // R11: one database holds at most one context of a tenant. Counted over the whole set, defaults included.
        Map<String, String> effective = effectivePlacements(settings);
        if (new HashSet<>(effective.values()).size() != effective.size()) {
            found.add("placements: two contexts share one database");
        }
    }

    /** The database of every context: the one asked for, else the context's default. */
    private Map<String, String> effectivePlacements(RegistryProperties settings) {
        Map<String, String> effective = new LinkedHashMap<>();
        settings.contexts().keySet().stream().sorted().forEach(context -> {
            String asked = placements == null ? null : placements.get(context);
            effective.put(context, asked != null ? asked : settings.contexts().get(context).defaultDatabase());
        });
        return effective;
    }

    private void checkFirstAdmin(List<String> found, Set<TenantMode> known) {
        boolean people = known.contains(TenantMode.REALM) || known.contains(TenantMode.ORGANIZATION);
        if (firstAdmin == null) {
            if (people) {
                found.add("firstAdmin: required with the realm or organization mode");
            }
            return;
        }
        if (!people) {
            found.add("firstAdmin: only with the realm or organization mode");
            return;
        }
        if (firstAdmin.username() == null || !USERNAME.matcher(firstAdmin.username()).matches()) {
            found.add("firstAdmin.username: must match ^[a-z0-9._@-]{3,100}$");
        }
        if (firstAdmin.email() == null || firstAdmin.email().length() > EMAIL_MAX
                || !EMAIL.matcher(firstAdmin.email()).matches()) {
            found.add("firstAdmin.email: must be an email address");
        }
    }

    private void checkApiClient(List<String> found, Set<TenantMode> known) {
        if (apiClient == null) {
            return;
        }
        if (!known.contains(TenantMode.API_CLIENT)) {
            found.add("apiClient: only with the api-client mode");
            return;
        }
        String auth = apiClient.auth() == null ? CLIENT_SECRET : apiClient.auth();
        if (!CLIENT_SECRET.equals(auth) && !PRIVATE_KEY_JWT.equals(auth)) {
            found.add("apiClient.auth: must be client-secret or private-key-jwt");
        } else if (PRIVATE_KEY_JWT.equals(auth) && !isHttps(apiClient.jwksUrl())) {
            found.add("apiClient.jwksUrl: an https URL is required with private-key-jwt");
        }
    }

    private static boolean isHttps(String url) {
        if (url == null) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && !uri.getHost().isBlank();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The rules of an offboarding policy asked for in a request, for a new tenant and for a patch. */
    static void checkOffboarding(Offboarding offboarding, List<String> found) {
        if (offboarding == null) {
            return;
        }
        if (offboarding.graceDays() != null && (offboarding.graceDays() < 0 || offboarding.graceDays() > DAYS_MAX)) {
            found.add("offboarding.graceDays: must be 0 to 3650");
        }
        if (offboarding.dataRetentionDays() != null
                && (offboarding.dataRetentionDays() < 0 || offboarding.dataRetentionDays() > DAYS_MAX)) {
            found.add("offboarding.dataRetentionDays: must be 0 to 3650");
        }
        if (offboarding.auditRetention() != null) {
            try {
                AuditRetention.parse(offboarding.auditRetention());
            } catch (IllegalArgumentException e) {
                found.add(AuditRetention.overMax(offboarding.auditRetention())
                        ? "offboarding.auditRetention: must be at most " + AuditRetention.MAX_YEARS + " years"
                        : "offboarding.auditRetention: must be with-data or a period such as P2Y");
            }
        }
    }

    /**
     * The provisioning tenant this request describes: version 0, no identity yet, hosts normalized with the default
     * host first, every context placed.
     *
     * @throws AppException {@code FIELD_INVALID} naming the violations (no values), when the request breaks a rule
     */
    public Tenant toTenant(RegistryProperties settings, Clock clock) {
        List<String> violations = violations(settings);
        if (!violations.isEmpty()) {
            throw new AppException(ErrorCode.FIELD_INVALID, String.join("; ", violations));
        }
        Set<TenantMode> tenantModes = EnumSet.noneOf(TenantMode.class);
        modes.forEach(mode -> tenantModes.add(TenantMode.of(mode)));
        Instant now = clock.instant();
        Map<String, Placement> placed = new LinkedHashMap<>();
        effectivePlacements(settings).forEach((context, database) -> placed.put(context, new Placement(database, Slug.schema(id))));
        OffboardingPolicy policy = merged(offboarding, OffboardingPolicy.defaults());
        Tenant.ApiClient client = !tenantModes.contains(TenantMode.API_CLIENT) ? null
                : apiClient == null ? new Tenant.ApiClient(CLIENT_SECRET, null)
                : new Tenant.ApiClient(apiClient.auth() == null ? CLIENT_SECRET : apiClient.auth(), apiClient.jwksUrl());
        return new Tenant(id, name, tenantModes, new Identity(null, null, List.of()), allHosts(settings, tenantModes),
                placed, TenantStatus.PROVISIONING, null, plan == null ? DEFAULT_PLAN : plan, policy,
                new Limits(requestsPerSecond == null ? settings.defaultRequestsPerSecond() : requestsPerSecond),
                firstAdmin, client, now, now, null, null, null, 0);
    }

    /** The policy with what the request states over {@code base}; the request must have no violation. */
    static OffboardingPolicy merged(Offboarding asked, OffboardingPolicy base) {
        return asked == null ? base : new OffboardingPolicy(
                asked.exportRequired() == null ? base.exportRequired() : asked.exportRequired(),
                asked.graceDays() == null ? base.graceDays() : asked.graceDays(),
                asked.dataRetentionDays() == null ? base.dataRetentionDays() : asked.dataRetentionDays(),
                asked.auditRetention() == null ? base.auditRetention() : AuditRetention.parse(asked.auditRetention()));
    }

    /** {@code <id>.<baseDomain>} first for a realm tenant, then the listed hosts, normalized and without a repeat. */
    private List<String> allHosts(RegistryProperties settings, Set<TenantMode> tenantModes) {
        List<String> all = new ArrayList<>();
        if (tenantModes.contains(TenantMode.REALM)) {
            all.add(Hosts.normalize(id + "." + settings.baseDomain()));
        }
        if (hosts != null) {
            for (String host : hosts) {
                String normalized = Hosts.normalize(host);
                if (!all.contains(normalized)) {
                    all.add(normalized);
                }
            }
        }
        return all;
    }
}
