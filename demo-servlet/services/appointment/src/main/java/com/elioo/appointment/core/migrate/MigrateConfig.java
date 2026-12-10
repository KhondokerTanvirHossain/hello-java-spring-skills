package com.elioo.appointment.core.migrate;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * The migrate run mode's beans (P51), present only in a run that sets {@code elioo.migrate}. A test
 * replaces {@link MigrateRunner} with one that records its exit instead of ending the JVM.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("'${elioo.migrate:}' != ''")
@EnableConfigurationProperties(MigrateProperties.class)
public class MigrateConfig {

    @Bean
    public MigrationSteps migrationSteps(ObjectProvider<MigrationStep> steps) {
        return new MigrationSteps(steps);
    }

    @Bean
    public MigrationPlan singleSchemaMigrationPlan(MigrateProperties properties, MigrationSteps steps,
            Environment environment) {
        return new SingleSchemaMigrationPlan(properties, steps, environment);
    }

    @Bean
    @ConditionalOnMissingBean(MigrateRunner.class)
    public MigrateRunner migrateRunner(MigrateProperties properties, MigrationPlan plan,
            ConfigurableApplicationContext context) {
        return new MigrateRunner(properties, plan, context, System::exit);
    }
}
