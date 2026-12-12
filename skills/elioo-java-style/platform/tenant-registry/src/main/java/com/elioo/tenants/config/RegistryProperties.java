package com.elioo.tenants.config;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import com.elioo.tenants.tenant.Hosts;
import com.elioo.tenants.tenant.Slug;

/**
 * The registry's own settings ({@code elioo.tenant-registry.*}, GUIDE §18): where each bounded context's tenant
 * schemas go, how the registry reaches Keycloak and the flags server, and the timings of its engine. The service
 * run binds them; the one-shot migrate run does not (see {@link RegistryConfig}). Passwords, client secrets and
 * tokens never show in a {@code toString}, so a logged value cannot leak one.
 *
 * @param databases              the database aliases, each the login {@code tenant_provisioner} of one database
 * @param contexts               the bounded contexts a tenant has a schema in, by name
 * @param baseDomain             the domain whose subdomains are the tenants' hosts
 * @param keycloak               the identity provider, through the overlay and the admin API
 * @param flags                  the flags server, which holds a tenant's overrides
 * @param audit                  whether the audit service holds tenant streams to export and remove
 * @param defaultRequestsPerSecond the rate limit of a tenant created without one
 * @param migrationTimeout       how long a provisioning tenant waits for every migration report
 * @param exportTimeout          how long an offboarding tenant waits for every export
 * @param stepPoll               how often the engine looks at a waiting step
 */
@ConfigurationProperties("elioo.tenant-registry")
@Validated
public record RegistryProperties(
        @NotNull Map<String, @Valid Database> databases,
        @NotNull Map<String, @Valid Context> contexts,
        @NotBlank String baseDomain,
        @Valid @NotNull Keycloak keycloak,
        @Valid @NotNull Flags flags,
        @Valid @NotNull Audit audit,
        @Min(1) @DefaultValue("50") int defaultRequestsPerSecond,
        @NotNull @DefaultValue("15m") Duration migrationTimeout,
        @NotNull @DefaultValue("6h") Duration exportTimeout,
        @NotNull @DefaultValue("5s") Duration stepPoll) {

    /** A context name: at most 25 characters, so "t_" + 31 + "__" + context + "_rw" is at most 63 bytes (plan 1's rule). */
    private static final Pattern CONTEXT_NAME = Pattern.compile("^[a-z][a-z0-9_]{0,24}$");
    /** A service name: at most 59 characters, so its login {@code app_<service>} fits Postgres' 63 bytes. */
    private static final Pattern SERVICE_NAME = Pattern.compile("^[a-z][a-z0-9-]{0,58}$");
    /** A database alias: the rule of {@code placements.*.database} in the {@code platform.tenant.v1} schema. */
    private static final Pattern DATABASE_ALIAS = Pattern.compile("^[a-z][a-z0-9-]{0,30}$");
    /**
     * The names no service may take, as the kit's {@code core.config.ServiceNames} has them (P51): {@code platform.*}
     * topics pass the tenant interceptor as the platform's own, and {@code tenant.*} is the tenant flag overrides'.
     */
    private static final Set<String> RESERVED_SERVICE_NAMES = Set.of("platform", "tenant");
    /** Why a reserved name is refused: the kit's {@code ServiceNames.REFUSAL}, word for word. */
    static final String RESERVED_SERVICE_NAME_REFUSAL = "spring.application.name must not be platform or tenant"
            + " (the platform's topics and the tenant flag overrides)";

    /**
     * A host's origin with {@code {host}} in it: a scheme, the host (the placeholder, maybe inside a longer name) and maybe
     * a port; no path, since the redirect URI, the post-logout URI and the web origin are all built from it.
     */
    private static final Pattern GATEWAY_ORIGIN = Pattern.compile("^https?://[a-z0-9.-]*\\{host}[a-z0-9.-]*(:[0-9]{1,5})?$");
    /** The longest slug, so {@code <slug>.<baseDomain>} is a host name of at most 253 characters. */
    private static final int LONGEST_SLUG = 31;

    /** True when the text is a context name, as {@code DatabaseProvisioner} needs one to build a role name. */
    public static boolean validContextName(String name) {
        return name != null && CONTEXT_NAME.matcher(name).matches();
    }

    /**
     * True when the text is a service name, as {@code DatabaseProvisioner} needs one to build a login name, and not
     * one of the names reserved for the platform ({@code platform}, {@code tenant}).
     */
    public static boolean validServiceName(String name) {
        return name != null && SERVICE_NAME.matcher(name).matches() && !RESERVED_SERVICE_NAMES.contains(name);
    }

    /**
     * Refuses a start whose contexts cannot be provisioned or whose names cannot be told apart: a name Postgres would
     * truncate, a database alias the event schema refuses, an unknown database, no service, a service named
     * {@code platform} or {@code tenant}, two contexts in one default database (R11: one database holds at most one
     * context of a tenant), a shared or admin realm that a tenant's realm could be named, a base domain that does not make
     * a host name, or a gateway origin that is not {@code http(s)://...{host}...[:port]}.
     */
    public RegistryProperties {
        if (baseDomain != null && !baseDomain.isBlank()) {
            String domain = Hosts.normalize(baseDomain);
            if (!Hosts.valid(domain) || domain.length() > Hosts.MAX_LENGTH - LONGEST_SLUG - 1) {
                throw new IllegalArgumentException("Base domain '" + baseDomain + "' is not a host name of at most "
                        + (Hosts.MAX_LENGTH - LONGEST_SLUG - 1) + " characters: <slug>.<base-domain> must be a host");
            }
            baseDomain = domain;
        }
        if (keycloak != null && keycloak.gatewayOrigin() != null && !GATEWAY_ORIGIN.matcher(keycloak.gatewayOrigin()).matches()) {
            throw new IllegalArgumentException("keycloak.gateway-origin '" + keycloak.gatewayOrigin() + "' is not an origin with"
                    + " {host} in it (" + GATEWAY_ORIGIN.pattern() + "), such as https://{host}");
        }
        if (databases != null) {
            databases.keySet().forEach(alias -> {
                if (alias == null || !DATABASE_ALIAS.matcher(alias).matches()) {
                    throw new IllegalArgumentException("Database alias '" + alias + "' is not a database alias ("
                            + DATABASE_ALIAS.pattern() + "): the tenant event's placements could not carry it");
                }
            });
        }
        if (keycloak != null && keycloak.realmPrefix() != null) {
            for (String realm : new String[] {keycloak.sharedRealm(), keycloak.adminRealm()}) {
                if (realm != null && realm.startsWith(keycloak.realmPrefix())
                        && Slug.valid(realm.substring(keycloak.realmPrefix().length()))) {
                    throw new IllegalArgumentException("Realm '" + realm + "' is the realm prefix '" + keycloak.realmPrefix()
                            + "' and a tenant slug: a tenant of that slug would be given this realm");
                }
            }
        }
        if (contexts != null) {
            Map<String, String> contextOfDatabase = new HashMap<>();
            contexts.forEach((name, context) -> {
                if (context != null && context.defaultDatabase() != null) {
                    String other = contextOfDatabase.putIfAbsent(context.defaultDatabase(), name);
                    if (other != null) {
                        throw new IllegalArgumentException("Contexts '" + other + "' and '" + name + "' share the default"
                                + " database '" + context.defaultDatabase() + "': one database holds at most one context of a tenant");
                    }
                }
            });
            contexts.forEach((name, context) -> {
                if (!validContextName(name)) {
                    throw new IllegalArgumentException("Context name '" + name + "' is not a context name"
                            + " (" + CONTEXT_NAME.pattern() + "): a tenant role name must fit 63 bytes");
                }
                if (context == null) {
                    throw new IllegalArgumentException("Context '" + name + "' has no settings");
                }
                if (databases == null || !databases.containsKey(context.defaultDatabase())) {
                    throw new IllegalArgumentException("Context '" + name + "' names the database '"
                            + context.defaultDatabase() + "', which is not one of the configured databases");
                }
                if (context.services() == null || context.services().isEmpty()) {
                    throw new IllegalArgumentException("Context '" + name + "' has no services");
                }
                context.services().forEach(service -> {
                    if (service == null || !SERVICE_NAME.matcher(service).matches()) {
                        throw new IllegalArgumentException("Context '" + name + "' names '" + service
                                + "', which is not a service name (" + SERVICE_NAME.pattern() + ")");
                    }
                    if (RESERVED_SERVICE_NAMES.contains(service)) {
                        throw new IllegalArgumentException("Context '" + name + "' names a reserved service: "
                                + RESERVED_SERVICE_NAME_REFUSAL);
                    }
                });
            });
        }
    }

    /**
     * The login the registry provisions one database with: {@code tenant_provisioner}.
     *
     * @param url      the JDBC URL
     * @param username the login (tenant_provisioner)
     * @param password its password; never shown by toString
     */
    public record Database(@NotBlank String url, @NotBlank String username, String password) {

        @Override
        public String toString() {
            return "Database[url=" + url + ", username=" + username + ", password=" + mask(password) + "]";
        }
    }

    /**
     * One bounded context.
     *
     * @param defaultDatabase the alias of the database a tenant's schema goes to unless it is placed elsewhere
     * @param services        the services that use the context's schema, by name
     */
    public record Context(@NotBlank String defaultDatabase, @NotEmpty List<String> services) {
    }

    /**
     * The identity provider.
     *
     * @param url                      Keycloak's base URL
     * @param adminRealm               the realm the admin user signs in to
     * @param adminUser                the admin user
     * @param adminPassword            its password; never shown
     * @param sharedRealm              the realm of the organization and api-client modes
     * @param realmPrefix              a tenant realm is this + the slug ({@code t-})
     * @param organizationDomainSuffix an organization's one unverified domain is the slug + "." + this
     * @param overlayEnv               where the overlay env file is rendered
     * @param overlayDir               the folder holding apply-overlay.sh and overlay-lib.sh
     * @param kcadm                    the kcadm.sh the overlay runs
     * @param gatewayClientSecret      the one secret of the gateway client in every tenant realm; never shown
     * @param auditConsoleClientSecret the one secret of the audit console client in every tenant realm; never shown
     * @param firstAdminRole           the role a tenant's first admin gets ({@code admin})
     * @param apiClientRoles           the roles an API client's service account gets (the overlay's API_CLIENT_ROLES)
     * @param gatewayOrigin            a tenant host's origin, with {@code {host}} in it: https://{host}
     */
    public record Keycloak(
            @NotBlank String url,
            @NotBlank String adminRealm,
            @NotBlank String adminUser,
            String adminPassword,
            @NotBlank String sharedRealm,
            @NotBlank String realmPrefix,
            @NotBlank String organizationDomainSuffix,
            @NotBlank String overlayEnv,
            @NotBlank String overlayDir,
            @NotBlank String kcadm,
            String gatewayClientSecret,
            String auditConsoleClientSecret,
            @NotBlank String firstAdminRole,
            @NotEmpty List<String> apiClientRoles,
            @NotBlank String gatewayOrigin) {

        /** A trailing slash of the URL is dropped: every path the registry and the overlay add starts with one. */
        public Keycloak {
            if (url != null) {
                url = url.replaceAll("/+$", "");
            }
        }

        @Override
        public String toString() {
            return "Keycloak[url=" + url + ", adminRealm=" + adminRealm + ", adminUser=" + adminUser
                    + ", adminPassword=" + mask(adminPassword) + ", sharedRealm=" + sharedRealm
                    + ", realmPrefix=" + realmPrefix + ", organizationDomainSuffix=" + organizationDomainSuffix
                    + ", overlayEnv=" + overlayEnv + ", overlayDir=" + overlayDir + ", kcadm=" + kcadm
                    + ", gatewayClientSecret=" + mask(gatewayClientSecret)
                    + ", auditConsoleClientSecret=" + mask(auditConsoleClientSecret)
                    + ", firstAdminRole=" + firstAdminRole + ", apiClientRoles=" + apiClientRoles
                    + ", gatewayOrigin=" + gatewayOrigin + "]";
        }
    }

    /**
     * The flags server.
     *
     * @param url      its base URL; blank turns the flag seeding off
     * @param token    the token of its tenant endpoint; never shown
     * @param defaults a feature uid and the value a new tenant starts with
     */
    public record Flags(String url, String token, @NotNull Map<String, Boolean> defaults) {

        /** True when a flags server is configured. */
        public boolean enabled() {
            return url != null && !url.isBlank();
        }

        @Override
        public String toString() {
            return "Flags[url=" + url + ", token=" + mask(token) + ", defaults=" + defaults + "]";
        }
    }

    /**
     * The audit service.
     *
     * @param enabled whether it holds tenant streams, so an export and a removal are asked of it
     */
    public record Audit(boolean enabled) {
    }

    private static String mask(String secret) {
        return secret == null || secret.isEmpty() ? "<none>" : "***";
    }
}
