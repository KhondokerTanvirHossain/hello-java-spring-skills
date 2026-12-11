package com.elioo.appointment.core.config;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Whether the service has the tenancy layer's databases, a pool per alias ({@code DatabaseAliases}, P51): tenancy on
 * ({@code elioo.tenancy.enabled}), a platform database named ({@code elioo.tenancy.platform-database}) and tenants placed
 * in schemas of their own ({@code elioo.tenancy.isolation=schema}, the default; R20). The tenancy layer's
 * {@code TenancyDataConfig} is made on {@link Present}, so a configuration that needs one bean per database decides on
 * the same settings, before any bean exists, whatever order the configurations are read in. Each setting is read as
 * {@code @ConditionalOnProperty} reads it.
 */
public final class DatabaseAliasesCondition {

    private DatabaseAliasesCondition() {
    }

    /** Whether the settings give the service the databases. */
    static boolean present(Environment environment) {
        return set(environment, "elioo.tenancy.enabled") && set(environment, "elioo.tenancy.platform-database")
                && "schema".equalsIgnoreCase(environment.getProperty("elioo.tenancy.isolation", "schema"));
    }

    /** {@code @ConditionalOnProperty(name)}: present, and not {@code false}. */
    private static boolean set(Environment environment, String name) {
        String value = environment.getProperty(name);
        return value != null && !"false".equalsIgnoreCase(value);
    }

    /** The service has the databases: there is a {@code DatabaseAliases} bean. */
    public static final class Present extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return present(context.getEnvironment()) ? ConditionOutcome.match("tenants placed on database aliases")
                    : ConditionOutcome.noMatch("no tenant data path: one database");
        }
    }

    /** The service has one database, as without tenancy: there is no {@code DatabaseAliases} bean. */
    public static final class Absent extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return present(context.getEnvironment()) ? ConditionOutcome.noMatch("tenants placed on database aliases")
                    : ConditionOutcome.match("no tenant data path: one database");
        }
    }
}
