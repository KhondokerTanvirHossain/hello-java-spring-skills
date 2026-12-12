package com.elioo.appointment.core.tenancy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.ResolvableType;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.elioo.appointment.core.config.ServiceNames;

/**
 * Refuses to start a service with tenancy whose settings would break it quietly (P51). It runs before any ordinary
 * bean is created, so each refusal names its setting instead of surfacing later as a binding or SQL error:
 * <ul>
 *   <li>{@code elioo.security.mode=trust-gateway}: the tenant comes from a verified token's claims only, and that mode
 *       has none;</li>
 *   <li>{@code spring.liquibase.enabled=true} (Boot's default when unset): Liquibase at start-up would apply a master
 *       changelog to one schema, while the migrator owns the tenant, {@code ref} and {@code platform} changelogs
 *       (R6); with {@code isolation=rls} the migrate run applies the master changelog, as the migrator's login;</li>
 *   <li>{@code elioo.tenancy.issuer-base} set but not ending in {@code /realms/}: a tenant's issuer is the base plus its
 *       realm, so any other base names no realm's issuer and every realm token would be refused;</li>
 *   <li>{@code elioo.tenancy.internal-issuer-base} set but not ending in {@code /realms/}: a realm's keys are fetched from
 *       the base plus its realm, so any other base names no realm's key set;</li>
 *   <li>{@code elioo.tenancy.internal-issuer-base} set without {@code elioo.tenancy.issuer-base}: it serves realm
 *       issuers only, and without the issuer base there are none, so it would be ignored without a word;</li>
 *   <li>{@code spring.application.name} {@code platform} or {@code tenant} ({@link ServiceNames}): the tenant
 *       interceptor passes {@code platform.*} topics with no tenant check, and {@code tenant.*} is the tenant flag
 *       overrides' namespace;</li>
 * </ul>
 * With {@code elioo.tenancy.isolation=schema} (the default), the tenant data path's settings too:
 * <ul>
 *   <li>{@code elioo.tenancy.platform-database} missing, or naming no alias of {@code elioo.tenancy.databases}: the
 *       platform tables and every piece of work with no tenant need a database. The alias must be one of the map's
 *       keys exactly, as the pools are found by it: {@code shared1} does not name {@code shared-1}, and a value that
 *       is no property name ({@code Shared_1}) is refused like any other;</li>
 *   <li>{@code elioo.messaging.outbox-table} other than {@code platform.outbox_event}: every tenant's events go to the
 *       platform table, whose {@code tenant_id} the column default fills (R9).</li>
 * </ul>
 * With {@code isolation=rls} (identity only, R20) the service has no platform database and keeps the kit's tables in
 * its own schema, so the tenant data path's settings are refused instead: a service laid down for {@code schema} and
 * switched to {@code rls} would otherwise start on tables an identity-only service neither migrates nor isolates:
 * <ul>
 *   <li>{@code elioo.tenancy.platform-database} set;</li>
 *   <li>{@code elioo.messaging.outbox-table} or {@code elioo.idempotency.table} naming a table of the {@code platform}
 *       schema.</li>
 * </ul>
 * Every reason is reported at once. The message names settings, never their values (D17).
 */
@Component
@ConditionalOnProperty("elioo.tenancy.enabled")
public class TenancyStartupCheck implements BeanFactoryPostProcessor, EnvironmentAware {

    /** The outbox every service with tenancy writes. */
    public static final String PLATFORM_OUTBOX = "platform.outbox_event";

    /** The kit's own tables a service with identity-only tenancy keeps in its schema, not in {@code platform}. */
    private static final List<String> OWN_TABLES = List.of("elioo.messaging.outbox-table", "elioo.idempotency.table");

    /** {@code elioo.tenancy.databases}: each alias with its settings, keyed as the pools are. */
    private static final Bindable<Map<String, Map<String, String>>> DATABASES = Bindable.of(
            ResolvableType.forClassWithGenerics(Map.class, ResolvableType.forClass(String.class),
                    ResolvableType.forClassWithGenerics(Map.class, String.class, String.class)));

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        List<String> refused = new ArrayList<>();
        if ("trust-gateway".equals(environment.getProperty("elioo.security.mode"))) {
            refused.add("elioo.security.mode=trust-gateway (a tenant comes only from a verified token)");
        }
        if (environment.getProperty("spring.liquibase.enabled", Boolean.class, true)) {
            refused.add("spring.liquibase.enabled must be false (the migrator applies the changelogs, R6)");
        }
        String issuerBase = TenantIssuers.normalisedBase(environment.getProperty("elioo.tenancy.issuer-base"));
        if (issuerBase != null && !issuerBase.endsWith("/realms/")) {
            refused.add("elioo.tenancy.issuer-base must end in /realms/");
        }
        String internalIssuerBase = TenantIssuers.normalisedBase(environment.getProperty("elioo.tenancy.internal-issuer-base"));
        if (internalIssuerBase != null && !internalIssuerBase.endsWith("/realms/")) {
            refused.add("elioo.tenancy.internal-issuer-base must end in /realms/");
        }
        if (internalIssuerBase != null && issuerBase == null) {
            refused.add("elioo.tenancy.internal-issuer-base needs elioo.tenancy.issuer-base"
                    + " (it serves realm issuers only)");
        }
        if (ServiceNames.isReserved(environment.getProperty("spring.application.name"))) {
            refused.add(ServiceNames.REFUSAL);
        }
        if (TenancyProperties.SCHEMA.equals(environment.getProperty("elioo.tenancy.isolation", TenancyProperties.SCHEMA))) {
            String platform = environment.getProperty("elioo.tenancy.platform-database");
            if (!StringUtils.hasText(platform)) {
                refused.add("elioo.tenancy.platform-database is missing");
            } else if (!isAlias(platform)) {
                refused.add("elioo.tenancy.platform-database names no alias of elioo.tenancy.databases");
            }
            if (!PLATFORM_OUTBOX.equals(environment.getProperty("elioo.messaging.outbox-table"))) {
                refused.add("elioo.messaging.outbox-table must be " + PLATFORM_OUTBOX + " (R9)");
            }
        } else {
            if (StringUtils.hasText(environment.getProperty("elioo.tenancy.platform-database"))) {
                refused.add("elioo.tenancy.platform-database must not be set with isolation=rls (R20)");
            }
            for (String table : OWN_TABLES) {
                String value = environment.getProperty(table, "");
                if (value.trim().toLowerCase(Locale.ROOT).startsWith("platform.")) {
                    refused.add(table + " must name a table of the service's own schema with isolation=rls (R20)");
                }
            }
        }
        if (!refused.isEmpty()) {
            throw new IllegalStateException("Tenancy cannot start (P51): " + String.join("; ", refused));
        }
    }

    /**
     * Whether the alias is a key of {@code elioo.tenancy.databases}, exactly: the map is bound whole, so the alias is
     * never made into a property name (relaxed binding would let {@code shared1} name {@code shared-1}, and a name
     * with {@code _} or capitals would throw, quoting it).
     */
    private boolean isAlias(String alias) {
        return Binder.get(environment).bind("elioo.tenancy.databases", DATABASES)
                .map(databases -> databases.containsKey(alias))
                .orElse(false);
    }
}
