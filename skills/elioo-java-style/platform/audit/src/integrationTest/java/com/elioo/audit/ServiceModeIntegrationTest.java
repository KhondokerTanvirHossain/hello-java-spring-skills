package com.elioo.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.web.context.WebApplicationContext;

import com.elioo.audit.digest.DigestJob;
import com.elioo.audit.digest.VerifyJob;
import com.elioo.audit.tenant.TenantRemoval;

import io.micrometer.core.instrument.MeterRegistry;

/** Which run mode holds which credentials (GUIDE §17). */
@DisplayName("The service run mode")
class ServiceModeIntegrationTest {

    /** The owner's variables are left out of the command line; the process environment must not hold them. */
    private static String[] serviceArgs() {
        return new String[] {
            "--AUDIT_DB_URL=" + AuditDatabase.POSTGRES.getJdbcUrl(),
            "--AUDIT_DB_USER=" + AuditDatabase.RUNTIME,
            "--AUDIT_DB_PASSWORD=" + AuditDatabase.RUNTIME_PASSWORD,
            "--server.port=0",
            "--server.address=127.0.0.1",
            AuditDatabase.digestArgs()[0],
            AuditDatabase.digestArgs()[1],
        };
    }

    @Test
    @DisplayName("it starts without the owner's credentials, on the runtime user, with Liquibase off and a 60 s"
            + " socket timeout")
    void serviceModeNeverReadsOwnerCredentials() throws SQLException {
        assertThat(System.getenv("AUDIT_DB_MIGRATION_PASSWORD")).as("the build's environment").isNull();
        assertThat(System.getenv("AUDIT_DB_MIGRATION_USER")).as("the build's environment").isNull();

        try (ConfigurableApplicationContext context = AuditApplication.start(serviceArgs())) {
            Environment environment = context.getEnvironment();
            assertThat(environment.getProperty("spring.datasource.username")).isEqualTo(AuditDatabase.RUNTIME);
            assertThat(environment.getProperty("spring.liquibase.enabled")).isEqualTo("false");
            assertThat(environment.getActiveProfiles()).doesNotContain("owner");
            assertThat(networkTimeoutMillis(context)).as("socketTimeout").isEqualTo(60_000);
        }
    }

    @Test
    @DisplayName("the migrate run mode runs as the owner without the runtime user's password, with no web server and"
            + " no socket timeout, and exits 0; AUDIT_TENANCY_ENABLED=true makes no tenancy bean there, and needs none of"
            + " the tenancy settings")
    void migrateRunsAsTheOwnerAndExitsZero() throws SQLException {
        ConfigurableApplicationContext context = AuditApplication.start("--elioo.audit.migrate",
                AuditDatabase.TENANCY_ON,
                "--AUDIT_DB_URL=" + AuditDatabase.POSTGRES.getJdbcUrl(),
                "--AUDIT_DB_USER=" + AuditDatabase.RUNTIME,
                "--AUDIT_DB_MIGRATION_USER=" + AuditDatabase.OWNER,
                "--AUDIT_DB_MIGRATION_PASSWORD=" + AuditDatabase.OWNER_PASSWORD);
        assertThat(context.getEnvironment().getProperty("spring.datasource.username")).isEqualTo(AuditDatabase.OWNER);
        assertThat(context.getEnvironment().getActiveProfiles()).contains("owner");
        assertThat(context).isNotInstanceOf(WebApplicationContext.class);
        assertThat(context.getBeansOfType(DigestJob.class)).as("jobs are the service's alone").isEmpty();
        assertThat(context.getEnvironment().getProperty("elioo.audit.tenancy.enabled")).isEqualTo("false");
        assertThat(context.getBeanNamesForType(TenantRemoval.class)).as("the registry's commands are the service's").isEmpty();
        assertThat(networkTimeoutMillis(context)).as("socketTimeout").isZero();
        assertThat(SpringApplication.exit(context)).isZero();
    }

    /** The driver's socket timeout on a pooled connection, as pgjdbc reports it. */
    private static int networkTimeoutMillis(ConfigurableApplicationContext context) throws SQLException {
        try (Connection connection = context.getBean(DataSource.class).getConnection()) {
            return connection.getNetworkTimeout();
        }
    }

    @Test
    @DisplayName("it schedules the digest and verify jobs; the chain gauge reads -1 until the first verification")
    void serviceSchedulesDigestAndVerifyJobs() {
        try (ConfigurableApplicationContext context = AuditApplication.start(serviceArgs())) {
            assertThat(context.getBeansOfType(DigestJob.class)).hasSize(1);
            assertThat(context.getBeansOfType(VerifyJob.class)).hasSize(1);
            MeterRegistry meters = context.getBean(MeterRegistry.class);
            assertThat(meters.get("audit.chain.intact").gauge().value()).isEqualTo(-1.0);
            assertThat(meters.get("audit.digest.last-written").gauge().value()).isZero();
        }
    }

    @Test
    @DisplayName("without a digest destination it refuses to start, naming the setting")
    void serviceWithoutDigestDestinationRefused() {
        String[] withoutDestination = Arrays.stream(serviceArgs())
                .filter(arg -> !arg.startsWith("--AUDIT_DIGEST_DESTINATION="))
                .toArray(String[]::new);

        assertThatThrownBy(() -> AuditApplication.start(withoutDestination))
                .rootCause()
                .hasMessageContaining("AUDIT_DIGEST_DESTINATION");
    }
}
