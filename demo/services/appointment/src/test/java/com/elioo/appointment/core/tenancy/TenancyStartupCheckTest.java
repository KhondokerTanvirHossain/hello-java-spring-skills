package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * A service with tenancy refuses settings that would break it quietly (P51): each refusal names its setting, and a
 * service whose settings are right starts.
 */
@DisplayName("TenancyStartupCheck")
class TenancyStartupCheckTest {

    /** The settings tenancy.properties gives a service, with one database alias. */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TenancyStartupCheck.class)
            .withPropertyValues(
                    "elioo.tenancy.enabled=true",
                    "elioo.security.mode=standard",
                    "spring.liquibase.enabled=false",
                    "elioo.messaging.outbox-table=platform.outbox_event",
                    "elioo.tenancy.platform-database=shared-1",
                    "elioo.tenancy.databases.shared-1.jdbc-url=jdbc:postgresql://db/service",
                    "elioo.tenancy.databases.shared-1.username=app_service",
                    "elioo.tenancy.databases.shared-1.max-pool-size=4");

    @Test
    @DisplayName("the settings tenancy.properties gives start")
    void rightSettingsStart() {
        runner.run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("trust-gateway mode is refused: a tenant comes only from a verified token")
    void trustGatewayRefused() {
        runner.withPropertyValues("elioo.security.mode=trust-gateway")
                .run(context -> assertRefused(context.getStartupFailure(), "elioo.security.mode=trust-gateway"));
    }

    @Test
    @DisplayName("Liquibase at start-up is refused, and so is leaving it unset (Boot's default runs it)")
    void liquibaseAtStartupRefused() {
        runner.withPropertyValues("spring.liquibase.enabled=true")
                .run(context -> assertRefused(context.getStartupFailure(), "spring.liquibase.enabled"));
        new ApplicationContextRunner()
                .withUserConfiguration(TenancyStartupCheck.class)
                .withPropertyValues(
                        "elioo.tenancy.enabled=true",
                        "elioo.messaging.outbox-table=platform.outbox_event",
                        "elioo.tenancy.platform-database=shared-1",
                        "elioo.tenancy.databases.shared-1.jdbc-url=jdbc:postgresql://db/service")
                .run(context -> assertRefused(context.getStartupFailure(), "spring.liquibase.enabled"));
    }

    @Test
    @DisplayName("a platform database that names no alias is refused, and so is none")
    void unknownPlatformDatabaseRefused() {
        runner.withPropertyValues("elioo.tenancy.platform-database=shared-2")
                .run(context -> assertRefused(context.getStartupFailure(),
                        "elioo.tenancy.platform-database names no alias"));
        runner.withPropertyValues("elioo.tenancy.platform-database=")
                .run(context -> assertRefused(context.getStartupFailure(), "elioo.tenancy.platform-database is missing"));
    }

    @Test
    @DisplayName("a platform database is an alias exactly: one that differs by a hyphen, or is no property name, is refused, naming the setting and not the value")
    void platformDatabaseMustBeAnAliasExactly() {
        runner.withPropertyValues("elioo.tenancy.platform-database=shared1")
                .run(context -> assertRefused(context.getStartupFailure(),
                        "elioo.tenancy.platform-database names no alias"));
        runner.withPropertyValues("elioo.tenancy.platform-database=Shared_1")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "elioo.tenancy.platform-database names no alias");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("Shared_1");
                });
    }

    @Test
    @DisplayName("an outbox other than platform.outbox_event is refused, naming the setting and not the value")
    void wrongOutboxTableRefused() {
        runner.withPropertyValues("elioo.messaging.outbox-table=service.outbox_event")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "elioo.messaging.outbox-table");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("service.outbox_event");
                });
    }

    @Test
    @DisplayName("an issuer base that does not end in /realms/ is refused, naming the setting and not the value; one that does starts")
    void issuerBaseNotEndingInRealmsRefused() {
        runner.withPropertyValues("elioo.tenancy.issuer-base=https://id.example.org/auth/")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "elioo.tenancy.issuer-base must end in /realms/");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("id.example.org");
                });
        runner.withPropertyValues("elioo.tenancy.issuer-base=https://id.example.org/realms/")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("an internal issuer base that does not end in /realms/ is refused as the issuer base is; one that does starts")
    void internalIssuerBaseMustEndWithRealms() {
        runner.withPropertyValues("elioo.tenancy.issuer-base=https://id.example.org/realms/",
                        "elioo.tenancy.internal-issuer-base=http://keycloak:8080/")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "elioo.tenancy.internal-issuer-base must end in /realms/");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("keycloak:8080");
                });
        runner.withPropertyValues("elioo.tenancy.issuer-base=https://id.example.org/realms/",
                        "elioo.tenancy.internal-issuer-base=http://keycloak:8080/realms/")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("an internal issuer base without an issuer base is refused, naming both settings and not the value")
    void internalIssuerBaseWithoutIssuerBaseRefused() {
        runner.withPropertyValues("elioo.tenancy.internal-issuer-base=http://keycloak:8080/realms/")
                .run(context -> {
                    assertRefused(context.getStartupFailure(),
                            "elioo.tenancy.internal-issuer-base needs elioo.tenancy.issuer-base");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("keycloak:8080");
                });
        runner.withPropertyValues("elioo.tenancy.issuer-base=", "elioo.tenancy.internal-issuer-base=")
                .run(context -> assertThat(context).as("both empty, as tenancy.properties leaves them").hasNotFailed());
    }

    @Test
    @DisplayName("a service named platform or tenant is refused: the platform's topics and the tenant flag overrides")
    void reservedServiceNameRefused() {
        for (String reserved : new String[] {"platform", "tenant"}) {
            runner.withPropertyValues("spring.application.name=" + reserved)
                    .run(context -> assertRefused(context.getStartupFailure(),
                            "spring.application.name must not be platform or tenant"));
        }
        runner.withPropertyValues("spring.application.name=health-record")
                .run(context -> assertThat(context).hasNotFailed());
    }

    /** An identity-only service's settings (R20): no platform database, its own outbox and idempotency tables. */
    private final ApplicationContextRunner rls = new ApplicationContextRunner()
            .withUserConfiguration(TenancyStartupCheck.class)
            .withPropertyValues(
                    "elioo.tenancy.enabled=true",
                    "elioo.tenancy.isolation=rls",
                    "elioo.security.mode=standard",
                    "spring.liquibase.enabled=false",
                    "elioo.messaging.outbox-table=meds.outbox_event",
                    "elioo.idempotency.table=meds.idempotency_key");

    @Test
    @DisplayName("isolation=rls starts with no platform database and its own outbox; trust-gateway and Liquibase at start-up are still refused")
    void rlsChecksOnlyTrustGatewayAndLiquibase() {
        rls.run(context -> assertThat(context).hasNotFailed());
        rls.withPropertyValues("elioo.security.mode=trust-gateway")
                .run(context -> assertRefused(context.getStartupFailure(), "elioo.security.mode=trust-gateway"));
        rls.withPropertyValues("spring.liquibase.enabled=true")
                .run(context -> assertRefused(context.getStartupFailure(), "spring.liquibase.enabled"));
    }

    @Test
    @DisplayName("isolation=rls with a platform database is refused (a schema render's settings), naming the setting and not its value")
    void rlsWithPlatformDatabaseRefused() {
        rls.withPropertyValues("elioo.tenancy.platform-database=shared-7")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "elioo.tenancy.platform-database");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("shared-7");
                });
        rls.withPropertyValues("elioo.tenancy.platform-database=")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("isolation=rls writing the platform outbox or idempotency table is refused, naming each setting and not its value")
    void rlsWithPlatformTablesRefused() {
        rls.withPropertyValues("elioo.messaging.outbox-table=platform.outbox_event")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "elioo.messaging.outbox-table");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("platform.outbox_event");
                });
        rls.withPropertyValues("elioo.idempotency.table=platform.idempotency_key")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "elioo.idempotency.table");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("platform.idempotency_key");
                });
        rls.withPropertyValues("elioo.messaging.outbox-table=platform.outbox_event",
                        "elioo.idempotency.table=platform.idempotency_key", "elioo.tenancy.platform-database=shared-1")
                .run(context -> assertRefused(context.getStartupFailure(),
                        "elioo.tenancy.platform-database", "elioo.messaging.outbox-table", "elioo.idempotency.table"));
    }

    @Test
    @DisplayName("without tenancy there is no check")
    void noCheckWithoutTenancy() {
        new ApplicationContextRunner()
                .withUserConfiguration(TenancyStartupCheck.class)
                .withPropertyValues("elioo.tenancy.enabled=false", "elioo.security.mode=trust-gateway")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TenancyStartupCheck.class));
    }

    private static void assertRefused(Throwable failure, String... naming) {
        assertThat(failure).isNotNull();
        assertThat(rootCauseOf(failure))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Tenancy cannot start (P51)")
                .hasMessageContainingAll(naming);
    }

    private static Throwable rootCauseOf(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
