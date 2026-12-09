package {{root}}.core.tenancy;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Refuses to start a service with tenancy whose settings would break it quietly (P51). It runs before any ordinary
 * bean is created, so each refusal names its setting instead of surfacing later as a binding or SQL error:
 * <ul>
 *   <li>{@code elioo.security.mode=trust-gateway}: the tenant comes from a verified token's claims only, and that mode
 *       has none;</li>
 *   <li>{@code spring.liquibase.enabled=true} (Boot's default when unset): Liquibase at start-up would apply a master
 *       changelog to one schema, while the migrator owns the tenant, {@code ref} and {@code platform} changelogs
 *       (R6); with {@code isolation=rls} the migrate run applies the master changelog, as the migrator's login;</li>
 * </ul>
 * With {@code elioo.tenancy.isolation=schema} (the default), the tenant data path's settings too:
 * <ul>
 *   <li>{@code elioo.tenancy.platform-database} missing, or naming no alias of {@code elioo.tenancy.databases}: the
 *       platform tables and every piece of work with no tenant need a database;</li>
 *   <li>{@code elioo.messaging.outbox-table} other than {@code platform.outbox_event}: every tenant's events go to the
 *       platform table, whose {@code tenant_id} the column default fills (R9).</li>
 * </ul>
 * With {@code isolation=rls} (identity only, R20) the service has no platform tables and writes its own outbox, so only
 * the first two apply. Every reason is reported at once. The message names settings, never their values (D17).
 */
@Component
@ConditionalOnProperty("elioo.tenancy.enabled")
public class TenancyStartupCheck implements BeanFactoryPostProcessor, EnvironmentAware {

    /** The outbox every service with tenancy writes. */
    public static final String PLATFORM_OUTBOX = "platform.outbox_event";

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
        }
        if (!refused.isEmpty()) {
            throw new IllegalStateException("Tenancy cannot start (P51): " + String.join("; ", refused));
        }
    }

    private boolean isAlias(String alias) {
        return Binder.get(environment)
                .bind("elioo.tenancy.databases." + alias, Bindable.mapOf(String.class, String.class))
                .isBound();
    }
}
