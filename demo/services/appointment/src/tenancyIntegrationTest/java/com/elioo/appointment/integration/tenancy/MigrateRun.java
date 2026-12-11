package com.elioo.appointment.integration.tenancy;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.test.context.DynamicPropertyRegistry;

import com.elioo.appointment.core.migrate.MigrateProperties;
import com.elioo.appointment.core.migrate.MigrateRunner;
import com.elioo.appointment.core.migrate.MigrationPlan;
import com.elioo.appointment.core.migrate.MigrationSteps;
import com.elioo.appointment.core.tenancy.ExportRunner;
import com.elioo.appointment.core.tenancy.TenancyProperties;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantExporter;
import com.elioo.appointment.core.tenancy.TenantSchemaMigrator;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.TestTenancy;
import com.elioo.appointment.integration.security.TestJwts;
import com.elioo.appointment.integration.security.TestPublicRoute;
import com.elioo.appointment.integration.security.TestSecurityConfig;

/**
 * A migrate run of the service on the reactive stack, as the migrate and export tests start it (P51): the real application
 * ({@link SpringApplication}, the migrate run's lazy context), its settings as command-line arguments against the test's
 * own databases, the exit recorded instead of {@code System.exit}, and the kit's test tenant changelog
 * ({@link TenancySql#TEST_TENANT_CHANGELOG}) instead of the service's. The servlet stack's helper of the same name has
 * the same API.
 */
final class MigrateRun {

    private MigrateRun() {
    }

    /**
     * The service's own settings for a run against {@code databases} (the database each alias names;
     * {@link TenancySql#SHARED_ALIAS}'s is the platform database) and the broker, as command-line arguments:
     * {@code more} wins over them, and {@code --elioo.migrate=<mode>} comes last.
     */
    static String[] arguments(Map<String, String> databases, List<String> bootstrapServers, String mode,
            Map<String, String> more) {
        return arguments(databases, bootstrapServers, more, "elioo.migrate", mode);
    }

    /** The same settings for an export run: {@code --elioo.export=<slug>} comes last. */
    static String[] exportArguments(Map<String, String> databases, List<String> bootstrapServers, String slug,
            Map<String, String> more) {
        return arguments(databases, bootstrapServers, more, "elioo.export", slug);
    }

    private static String[] arguments(Map<String, String> databases, List<String> bootstrapServers,
            Map<String, String> more, String run, String value) {
        Map<String, String> args = new LinkedHashMap<>();
        String shared = databases.get(TenancySql.SHARED_ALIAS);
        args.put("spring.r2dbc.url", TenancySql.r2dbcUrl(shared));
        args.put("spring.r2dbc.username", TenancySql.APP_LOGIN);
        args.put("spring.r2dbc.password", TenancySql.APP_PASSWORD);
        args.put("spring.liquibase.url", TenancySql.jdbcUrl(shared));
        args.put("spring.liquibase.user", TenancySql.APP_LOGIN);
        args.put("spring.liquibase.password", TenancySql.APP_PASSWORD);
        args.put("elioo.migrate.username", TenancySql.MIGRATOR_LOGIN);
        args.put("elioo.migrate.password", TenancySql.MIGRATOR_PASSWORD);
        args.put("elioo.tenancy.platform-database", TenancySql.SHARED_ALIAS);
        args.put("spring.kafka.bootstrap-servers", String.join(",", bootstrapServers));
        databases.forEach((alias, database) -> {
            String prefix = "elioo.tenancy.databases." + alias + ".";
            args.put(prefix + "jdbc-url", TenancySql.jdbcUrl(database));
            args.put(prefix + "r2dbc-url", TenancySql.r2dbcUrl(database));
            args.put(prefix + "username", TenancySql.APP_LOGIN);
            args.put(prefix + "password", TenancySql.APP_PASSWORD);
            args.put(prefix + "max-pool-size", "2");
        });
        args.put("spring.security.oauth2.resourceserver.jwt.audiences", TestJwts.AUDIENCE);
        args.put("elioo.security.roles", String.join(",", AbstractIntegrationTest.serviceRoles()) + ","
                + String.join(",", AbstractIntegrationTest.KIT_TEST_ROLES));
        args.put("spring.profiles.active", "test,integration");
        args.put("management.tracing.export.otlp.enabled", "false");
        args.put("management.otlp.metrics.export.enabled", "false");
        // The tenancy layer points the tenant directory at tenancy/test-tenants.json; this run's own databases and
        // logins, set above, win over the shared ones it registers for every other test.
        TestTenancy.properties(new DynamicPropertyRegistry() {
            @Override
            public void add(String name, Supplier<Object> valueSupplier) {
                args.putIfAbsent(name, String.valueOf(valueSupplier.get()));
            }
        });
        args.putAll(more);
        args.put(run, value);
        return args.entrySet().stream().map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
                .toArray(String[]::new);
    }

    /**
     * The service, with {@code configurations} before its own: each exit goes to {@code exits}, and {@code started}
     * gets the context as the run starts, Logback set up (Boot resets it as each run starts, which stops and drops an
     * appender added before).
     */
    static SpringApplication application(IntConsumer exits, Consumer<ConfigurableApplicationContext> started,
            Class<?>... configurations) {
        List<Class<?>> sources = new ArrayList<>(List.of(RecordedExit.class, TestChangelog.class));
        sources.addAll(List.of(configurations));
        sources.addAll(List.of(TestSecurityConfig.class, TestPublicRoute.class, com.elioo.appointment.AppointmentApplication.class));
        SpringApplication application = new SpringApplication(sources.toArray(Class<?>[]::new));
        application.addInitializers(context -> {
            context.getBeanFactory().registerSingleton("integrationTestsOut", new IntegrationTestsOut());
            context.getBeanFactory().registerSingleton("recordedExits", new Exits(exits));
        });
        application.addInitializers(started::accept);
        return application;
    }

    /** Keeps the tests' own configurations (this package, every other integration test's) out of the scan. */
    private static final class IntegrationTestsOut extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
            return reader.getClassMetadata().getClassName().startsWith("com.elioo.appointment.integration.");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IntegrationTestsOut;
        }

        @Override
        public int hashCode() {
            return IntegrationTestsOut.class.hashCode();
        }
    }

    /** Where a run's exits go. */
    record Exits(IntConsumer sink) {
    }

    // The run's own bean classes carry no @Configuration (their @Bean methods work as they are): every other integration
    // test's context scans this package, and would take them up.

    /** The exit goes to the run's {@link Exits}; the service's own runners would end the JVM. */
    static class RecordedExit {
        @Bean
        @ConditionalOnExpression("'${elioo.migrate:}' != ''")
        MigrateRunner migrateRunner(MigrateProperties properties, MigrationPlan plan, ConfigurableApplicationContext context,
                Exits exits) {
            return new MigrateRunner(properties, plan, context, exits.sink());
        }

        @Bean
        @ConditionalOnExpression("'${elioo.export:}' != ''")
        ExportRunner exportRunner(Environment environment, MigrateProperties migrate, ObjectProvider<TenantExporter> exporter,
                ObjectProvider<TenantDirectory> directory, ConfigurableApplicationContext context, Exits exits) {
            return new ExportRunner(environment, migrate, exporter.getIfAvailable(), directory.getIfAvailable(), context,
                    exits.sink());
        }
    }

    /** The kit's test tenant changelog instead of the service's (which has no changeset in the kit alone). */
    static class TestChangelog {
        @Bean
        @Primary
        TenantSchemaMigrator testTenantSchemaMigrator(TenancyProperties tenancy, MigrateProperties migrate,
                MigrationSteps steps, Clock clock) {
            return new TenantSchemaMigrator(tenancy, migrate, TenancySql.SERVICE, clock, steps,
                    TenancySql.TEST_TENANT_CHANGELOG);
        }
    }
}
