package com.elioo.audit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.web.context.WebApplicationContext;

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
        };
    }

    @Test
    @DisplayName("it starts without the owner's credentials, on the runtime user, with Liquibase off")
    void serviceModeNeverReadsOwnerCredentials() {
        assertThat(System.getenv("AUDIT_DB_MIGRATION_PASSWORD")).as("the build's environment").isNull();
        assertThat(System.getenv("AUDIT_DB_MIGRATION_USER")).as("the build's environment").isNull();

        try (ConfigurableApplicationContext context = AuditApplication.start(serviceArgs())) {
            Environment environment = context.getEnvironment();
            assertThat(environment.getProperty("spring.datasource.username")).isEqualTo(AuditDatabase.RUNTIME);
            assertThat(environment.getProperty("spring.liquibase.enabled")).isEqualTo("false");
            assertThat(environment.getActiveProfiles()).doesNotContain("owner");
        }
    }

    @Test
    @DisplayName("the migrate run mode runs as the owner without the runtime user's password, with no web server, and exits 0")
    void migrateRunsAsTheOwnerAndExitsZero() {
        ConfigurableApplicationContext context = AuditApplication.start("--elioo.audit.migrate",
                "--AUDIT_DB_URL=" + AuditDatabase.POSTGRES.getJdbcUrl(),
                "--AUDIT_DB_USER=" + AuditDatabase.RUNTIME,
                "--AUDIT_DB_MIGRATION_USER=" + AuditDatabase.OWNER,
                "--AUDIT_DB_MIGRATION_PASSWORD=" + AuditDatabase.OWNER_PASSWORD);
        assertThat(context.getEnvironment().getProperty("spring.datasource.username")).isEqualTo(AuditDatabase.OWNER);
        assertThat(context.getEnvironment().getActiveProfiles()).contains("owner");
        assertThat(context).isNotInstanceOf(WebApplicationContext.class);
        assertThat(SpringApplication.exit(context)).isZero();
    }
}
