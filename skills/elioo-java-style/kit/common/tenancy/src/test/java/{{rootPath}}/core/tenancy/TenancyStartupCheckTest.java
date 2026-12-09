package {{root}}.core.tenancy;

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
    @DisplayName("an outbox other than platform.outbox_event is refused, naming the setting and not the value")
    void wrongOutboxTableRefused() {
        runner.withPropertyValues("elioo.messaging.outbox-table=service.outbox_event")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "elioo.messaging.outbox-table");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("service.outbox_event");
                });
    }

    @Test
    @DisplayName("isolation=rls starts with no platform database and its own outbox; trust-gateway and Liquibase at start-up are still refused")
    void rlsChecksOnlyTrustGatewayAndLiquibase() {
        ApplicationContextRunner rls = new ApplicationContextRunner()
                .withUserConfiguration(TenancyStartupCheck.class)
                .withPropertyValues(
                        "elioo.tenancy.enabled=true",
                        "elioo.tenancy.isolation=rls",
                        "elioo.security.mode=standard",
                        "spring.liquibase.enabled=false",
                        "elioo.messaging.outbox-table=meds.outbox_event");

        rls.run(context -> assertThat(context).hasNotFailed());
        rls.withPropertyValues("elioo.security.mode=trust-gateway")
                .run(context -> assertRefused(context.getStartupFailure(), "elioo.security.mode=trust-gateway"));
        rls.withPropertyValues("spring.liquibase.enabled=true")
                .run(context -> assertRefused(context.getStartupFailure(), "spring.liquibase.enabled"));
    }

    @Test
    @DisplayName("without tenancy there is no check")
    void noCheckWithoutTenancy() {
        new ApplicationContextRunner()
                .withUserConfiguration(TenancyStartupCheck.class)
                .withPropertyValues("elioo.tenancy.enabled=false", "elioo.security.mode=trust-gateway")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TenancyStartupCheck.class));
    }

    private static void assertRefused(Throwable failure, String naming) {
        assertThat(failure).isNotNull();
        assertThat(rootCauseOf(failure))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Tenancy cannot start (P51)")
                .hasMessageContaining(naming);
    }

    private static Throwable rootCauseOf(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
