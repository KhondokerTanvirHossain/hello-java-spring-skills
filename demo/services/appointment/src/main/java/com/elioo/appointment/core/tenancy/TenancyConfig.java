package com.elioo.appointment.core.tenancy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import com.elioo.appointment.core.messaging.RepublishTenants;
import com.elioo.appointment.core.migrate.MigrateProperties;
import com.elioo.appointment.core.migrate.MigrationSteps;

import tools.jackson.databind.json.JsonMapper;

/**
 * The tenancy layer's wiring (P51): present only with {@code elioo.tenancy.enabled=true}. Identity (the directory, its
 * source and readiness, admission, realm issuers, the tenant metric tag) is here whatever the isolation; the migrate
 * beans across tenant schemas only with {@code elioo.tenancy.isolation=schema} (R20).
 */
@Configuration
@ConditionalOnProperty("elioo.tenancy.enabled")
@EnableConfigurationProperties(TenancyProperties.class)
public class TenancyConfig {

    /** A run with {@code --elioo.migrate=deploy|watch}. */
    private static final String MIGRATE_RUN = "'${elioo.migrate:}' != ''";
    /** How long a run waits for the tenant directory ({@code application.properties}); {@code MigrateProperties} reads it too. */
    private static final String DIRECTORY_TIMEOUT = "elioo.migrate.directory-timeout";
    /** The shared realm's issuer: the one issuer of a service without {@code elioo.tenancy.issuer-base}. */
    private static final String SHARED_ISSUER = "spring.security.oauth2.resourceserver.jwt.issuer-uri";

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
    TenantAdmission tenantAdmission(TenantDirectory directory, TenancyProperties properties, Environment environment) {
        return new TenantAdmission(directory, properties, environment.getProperty(SHARED_ISSUER));
    }

    /**
     * The issuers the service believes: the shared realm's ({@code spring.security.oauth2.resourceserver.jwt.issuer-uri}) and
     * the realm of every directory tenant that uses realm mode. Present only when {@code elioo.tenancy.issuer-base} is set.
     */
    @Bean
    @ConditionalOnExpression(TenantIssuers.ISSUER_BASE_SET)
    TenantIssuers tenantIssuers(TenantDirectory directory, TenancyProperties properties, Environment environment) {
        return new TenantIssuers(directory, properties, environment.getProperty(SHARED_ISSUER));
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
     * tenant data path ({@code elioo.tenancy.platform-database}, {@code isolation=schema}), as the login of
     * {@code elioo.migrate.*}. It, the migration reports and the plan across tenant schemas (watch included) exist only
     * with placements: with {@code isolation=rls} (R20) a migrate run keeps the one-schema plan of a service without
     * tenancy, and reports nothing.
     */
    @Bean
    @ConditionalOnExpression(MIGRATE_RUN)
    @ConditionalOnProperty("elioo.tenancy.platform-database")
    @ConditionalOnProperty(name = "elioo.tenancy.isolation", havingValue = "schema", matchIfMissing = true)
    TenantSchemaMigrator tenantSchemaMigrator(TenancyProperties tenancy, MigrateProperties migrate, MigrationSteps steps,
            Clock clock, Environment environment) {
        return new TenantSchemaMigrator(tenancy, migrate, environment.getRequiredProperty("spring.application.name"), clock,
                steps, TenantSchemaMigrator.TENANT_CHANGELOG);
    }

    /**
     * The producer the migration reports go out on. A migrate run switches the messaging layer off
     * ({@code elioo.messaging.enabled=false}), so the reports have a producer of their own, built here from the service's
     * {@code spring.kafka.*} settings (brokers, security, acks): it never logs a record (D17), and closes with the context.
     */
    @Bean
    @ConditionalOnExpression(MIGRATE_RUN)
    @ConditionalOnProperty("elioo.tenancy.platform-database")
    @ConditionalOnProperty(name = "elioo.tenancy.isolation", havingValue = "schema", matchIfMissing = true)
    MigrationReportProducer migrationReportProducer(ObjectProvider<KafkaProperties> kafka) {
        return new MigrationReportProducer(kafka.getObject().buildProducerProperties());
    }

    /** Publishes each schema's result on {@code elioo.tenancy.migration-topic} ({@code platform.tenant-migration.v1}). */
    @Bean
    @ConditionalOnExpression(MIGRATE_RUN)
    @ConditionalOnProperty("elioo.tenancy.platform-database")
    @ConditionalOnProperty(name = "elioo.tenancy.isolation", havingValue = "schema", matchIfMissing = true)
    TenantMigrationReporter tenantMigrationReporter(MigrationReportProducer producer, JsonMapper mapper,
            Environment environment) {
        return new TenantMigrationReporter(producer.template(), mapper,
                environment.getRequiredProperty("elioo.tenancy.migration-topic"));
    }

    /**
     * The migrate plan across tenant schemas, in place of the one-schema plan; it reports each schema's result and, in
     * watch mode, touches {@code elioo.migrate.ready-file}. The directory's source is a lifecycle bean: the context starts
     * it whether or not anything injects it, so the plan only waits for the directory it fills. The context closes the
     * plan, which ends a watch. A watch starts the export commands' listener once it watches (R21).
     */
    @Bean
    @Primary
    @ConditionalOnExpression(MIGRATE_RUN)
    @ConditionalOnProperty("elioo.tenancy.platform-database")
    @ConditionalOnProperty(name = "elioo.tenancy.isolation", havingValue = "schema", matchIfMissing = true)
    TenantMigrationPlan tenantMigrationPlan(TenantSchemaMigrator migrator, TenantDirectory directory,
            TenancyProperties tenancy, MigrateProperties migrate, TenantMigrationReporter reporter,
            ObjectProvider<TenantCommandListener> commands, Environment environment) {
        String readyFile = environment.getProperty("elioo.migrate.ready-file");
        return new TenantMigrationPlan(migrator, directory, tenancy, migrate, reporter,
                StringUtils.hasText(readyFile) ? Path.of(readyFile) : null,
                () -> commands.ifAvailable(TenantCommandListener::start));
    }

    /**
     * Every listener works in the tenant its record's {@code tenant-id} header names, and a record without one, or for a
     * tenant the directory holds as {@code removed}, goes to the dead-letter topic ({@link TenantRecordInterceptor}, on
     * every listener container factory). Static: a post-processor is made before the beans it processes; it asks for the
     * directory only once records arrive.
     */
    @Bean
    static TenantListenerFactories tenantListenerFactories(ObjectProvider<TenantDirectory> directory) {
        return new TenantListenerFactories(directory);
    }

    /**
     * The tenants a republish runs for ({@code --elioo.messaging.republish}, P51): every tenant the directory holds that
     * is not {@code removed} and, with {@code isolation=schema}, has a placement for this service's context. With
     * {@code isolation=rls} (R20) no tenant is placed, so it is every tenant not removed: the republisher runs in each
     * one's context, and the service's own transaction sets {@code app.tenant} from it, so row-level security shows it
     * that tenant's rows only. The directory is waited for, at most {@code elioo.migrate.directory-timeout}.
     */
    @Bean
    RepublishTenants republishTenants(TenantDirectory directory, TenancyProperties properties, Environment environment) {
        return new DirectoryRepublishTenants(directory, properties, () -> Binder.get(environment)
                .bind(DIRECTORY_TIMEOUT, Duration.class)
                .orElseThrow(() -> new IllegalStateException(DIRECTORY_TIMEOUT + " is not set")));
    }

    /** The readiness indicator {@code tenantRegistry}: the bean's name is the indicator's. */
    @Bean("tenantRegistry")
    TenantDirectoryHealth tenantRegistry(TenantDirectory directory) {
        return new TenantDirectoryHealth(directory);
    }

    /**
     * A Kafka producer of the tenancy layer's own, for a migrate run: no {@code ProducerFactory} or {@code KafkaTemplate}
     * bean, so the service's own (Boot's) stay as they are. String keys and values; a failed send is never logged with its
     * record (the reporter names the failure by class).
     */
    static final class MigrationReportProducer implements DisposableBean {

        private final DefaultKafkaProducerFactory<String, String> producers;
        private final KafkaTemplate<String, String> template;

        MigrationReportProducer(Map<String, Object> producerProperties) {
            Map<String, Object> properties = new HashMap<>(producerProperties);
            properties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
            properties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
            this.producers = new DefaultKafkaProducerFactory<>(properties);
            this.template = new KafkaTemplate<>(producers);
            this.template.setProducerListener(new ProducerListener<>() { });
        }

        KafkaTemplate<String, String> template() {
            return template;
        }

        @Override
        public void destroy() {
            producers.destroy();
        }
    }
}
