package {{root}}.core.tenancy;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.util.Assert;

import {{root}}.core.migrate.MigrateProperties;
import {{root}}.core.migrate.MigrationSteps;

/** The tenancy layer's wiring (P51): present only with {@code elioo.tenancy.enabled=true}. Later tasks add beans here. */
@Configuration
@ConditionalOnProperty("elioo.tenancy.enabled")
@EnableConfigurationProperties(TenancyProperties.class)
public class TenancyConfig {

    /** A run with {@code --elioo.migrate=deploy|watch}. */
    private static final String MIGRATE_RUN = "'${elioo.migrate:}' != ''";

    @Bean
    TenantRoutes tenantRoutes(TenancyProperties properties) {
        return new TenantRoutes(properties);
    }

    @Bean
    TenantDirectory tenantDirectory() {
        return new TenantDirectory();
    }

    /** What a service decides about a caller's tenant; the stack's admission filter asks it on every tenant route. */
    @Bean
    TenantAdmission tenantAdmission(TenantDirectory directory, TenancyProperties properties) {
        return new TenantAdmission(directory, properties);
    }

    /**
     * The issuers the service believes: the shared realm's ({@code spring.security.oauth2.resourceserver.jwt.issuer-uri}) and
     * the realm of every directory tenant that uses realm mode. Present only when {@code elioo.tenancy.issuer-base} is set.
     */
    @Bean
    @ConditionalOnExpression(TenantIssuers.ISSUER_BASE_SET)
    TenantIssuers tenantIssuers(TenantDirectory directory, TenancyProperties properties, Environment environment) {
        return new TenantIssuers(directory, properties,
                environment.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri"));
    }

    /** The {@code tenant} tag on the meters {@code elioo.tenancy.tenant-tagged-metrics} lists; Boot registers every {@code ObservationFilter} bean. */
    @Bean
    TenantObservationFilter tenantObservationFilter(TenantDirectory directory, TenancyProperties properties) {
        return new TenantObservationFilter(directory, properties);
    }

    /**
     * Fills the directory: the topic by default, or a JSON file ({@code elioo.tenancy.directory.source=file}). The
     * Kafka settings are the service's own ({@code spring.kafka.*}, security included), taken only for the topic.
     */
    @Bean
    TenantSource tenantSource(TenancyProperties properties, TenantDirectory directory,
            ObjectProvider<KafkaProperties> kafka, ResourceLoader resources) {
        TenancyProperties.Directory source = properties.directory();
        if ("file".equals(source.source())) {
            Assert.hasText(source.file(), "elioo.tenancy.directory.file is required with source=file");
            return new FileTenantSource(resources.getResource(source.file()), directory);
        }
        return new KafkaTenantSource(kafka.getObject().buildConsumerProperties(), source.topic(), directory);
    }

    /**
     * The migrator of the split changelogs (P51): only in a migrate run ({@code --elioo.migrate}) of a service with the
     * tenant data path ({@code elioo.tenancy.platform-database}), as the login of {@code elioo.migrate.*}.
     */
    @Bean
    @ConditionalOnExpression(MIGRATE_RUN)
    @ConditionalOnProperty("elioo.tenancy.platform-database")
    TenantSchemaMigrator tenantSchemaMigrator(TenancyProperties tenancy, MigrateProperties migrate, MigrationSteps steps,
            Clock clock, Environment environment) {
        return new TenantSchemaMigrator(tenancy, migrate, environment.getRequiredProperty("spring.application.name"), clock,
                steps, TenantSchemaMigrator.TENANT_CHANGELOG);
    }

    /**
     * The migrate plan across tenant schemas, in place of the one-schema plan. A migrate run makes its beans lazily, so the
     * plan takes the directory's source: the source is then made, and started with the context, before the plan waits
     * for the directory to catch up.
     */
    @Bean
    @Primary
    @ConditionalOnExpression(MIGRATE_RUN)
    @ConditionalOnProperty("elioo.tenancy.platform-database")
    TenantMigrationPlan tenantMigrationPlan(TenantSchemaMigrator migrator, TenantDirectory directory, TenantSource source,
            TenancyProperties tenancy, MigrateProperties migrate) {
        return new TenantMigrationPlan(migrator, directory, tenancy, migrate);
    }

    /** The readiness indicator {@code tenantRegistry}: the bean's name is the indicator's. */
    @Bean("tenantRegistry")
    TenantDirectoryHealth tenantRegistry(TenantDirectory directory) {
        return new TenantDirectoryHealth(directory);
    }
}
