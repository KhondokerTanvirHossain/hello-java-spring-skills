package com.elioo.appointment.core.tenancy;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import com.elioo.appointment.core.migrate.MigrateProperties;

import tools.jackson.databind.json.JsonMapper;

/**
 * The tenant export's wiring (P51, R21): present only in an export run ({@code --elioo.export=<slug>}) or a migrate
 * watch ({@code --elioo.migrate=watch}), both of which read the migrator's login ({@code elioo.migrate.*}). The exporter
 * and the command listener exist only with placements ({@code elioo.tenancy.platform-database},
 * {@code isolation=schema}), as the migrator across tenant schemas does. The export run's runner exists whatever the
 * tenancy: without an exporter (tenancy off, or {@code isolation=rls}) it refuses the run as a usage error (exit 2). A test
 * replaces {@link ExportRunner} with one that records its exit instead of ending the JVM.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("'${elioo.export:}' != '' or " + TenantExportConfig.WATCH)
@EnableConfigurationProperties(MigrateProperties.class)
public class TenantExportConfig {

    /** A watch run, {@code elioo.migrate} read as {@code MigrateMode} reads it: stripped, any case. */
    static final String WATCH = "'${elioo.migrate:}'.strip().toLowerCase() == 'watch'";

    /** Reads a tenant's schema as the migrator and writes its zip. */
    @Bean
    @ConditionalOnProperty("elioo.tenancy.enabled")
    @ConditionalOnProperty("elioo.tenancy.platform-database")
    @ConditionalOnProperty(name = "elioo.tenancy.isolation", havingValue = "schema", matchIfMissing = true)
    TenantExporter tenantExporter(TenancyProperties tenancy, MigrateProperties migrate, TenantDirectory directory, Clock clock,
            JsonMapper mapper, Environment environment) {
        return new TenantExporter(tenancy, migrate, directory, environment.getRequiredProperty("spring.application.name"),
                clock, mapper);
    }

    /** {@code --elioo.export=<slug>}: exports and exits. */
    @Bean
    @ConditionalOnExpression("'${elioo.export:}' != ''")
    @ConditionalOnMissingBean(ExportRunner.class)
    ExportRunner exportRunner(Environment environment, MigrateProperties migrate, ObjectProvider<TenantExporter> exporter,
            ObjectProvider<TenantDirectory> directory, ConfigurableApplicationContext context) {
        return new ExportRunner(environment, migrate, exporter.getIfAvailable(), directory.getIfAvailable(), context,
                System::exit);
    }

    /**
     * A watch's answers to {@code kind:"export"} commands, started by the watch once its deploy phase succeeded. Its
     * results go out on the migration reports' producer; its consumer takes the service's {@code spring.kafka.*}
     * settings. A destination of neither form refuses the watch's start; an empty one answers each export failed.
     */
    @Bean
    @ConditionalOnExpression(WATCH)
    @ConditionalOnProperty("elioo.tenancy.enabled")
    @ConditionalOnProperty("elioo.tenancy.platform-database")
    @ConditionalOnProperty(name = "elioo.tenancy.isolation", havingValue = "schema", matchIfMissing = true)
    TenantCommandListener tenantCommandListener(ObjectProvider<KafkaProperties> kafka, TenantDirectory directory,
            TenantExporter exporter, TenancyConfig.MigrationReportProducer producer, JsonMapper mapper, Clock clock,
            Environment environment) {
        String destination = environment.getProperty("elioo.export.destination");
        return new TenantCommandListener(kafka.getObject().buildConsumerProperties(),
                environment.getRequiredProperty("elioo.tenancy.command-topic"),
                environment.getRequiredProperty("elioo.tenancy.command-result-topic"), directory, exporter,
                StringUtils.hasText(destination) ? ExportDestination.parse(destination,
                        environment.getProperty("elioo.export.s3-endpoint"), environment.getProperty("elioo.export.s3-region"))
                        : null,
                producer.template(), mapper, clock);
    }
}
