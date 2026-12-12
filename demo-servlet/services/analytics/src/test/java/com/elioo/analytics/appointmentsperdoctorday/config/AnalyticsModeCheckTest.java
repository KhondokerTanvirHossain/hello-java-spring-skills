package com.elioo.analytics.appointmentsperdoctorday.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.support.ResourcePropertySource;

/**
 * The service refuses to start when {@code ANALYTICS_MODE} and {@code ELIOO_TENANCY_ENABLED} disagree, in either
 * direction, and starts when they agree (P52, GUIDE §19). The mode reaches the check through the service's own
 * {@code analytics.properties}, as it does at start-up. The context has no database at all, so the check needs none;
 * and a migrate run, which has no tenancy layer, is not checked.
 */
@DisplayName("AnalyticsModeCheck")
class AnalyticsModeCheckTest {

    /** The check alone, with the service's analytics.properties and no database. */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AnalyticsModeCheck.class)
            .withInitializer(AnalyticsModeCheckTest::importAnalyticsProperties);

    @Test
    @DisplayName("single with tenancy off starts")
    void singleWithTenancyOffStarts() {
        runner.withPropertyValues("ANALYTICS_MODE=single", "elioo.tenancy.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(AnalyticsModeCheck.class));
    }

    @Test
    @DisplayName("tenancy with tenancy on starts")
    void tenancyWithTenancyOnStarts() {
        runner.withPropertyValues("ANALYTICS_MODE=tenancy", "elioo.tenancy.enabled=true")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(AnalyticsModeCheck.class));
    }

    @Test
    @DisplayName("tenancy with tenancy off is refused, naming both switches: every report would come back empty")
    void tenancyWithTenancyOffRefused() {
        runner.withPropertyValues("ANALYTICS_MODE=tenancy", "elioo.tenancy.enabled=false")
                .run(context -> assertRefused(context.getStartupFailure(),
                        "ANALYTICS_MODE (spring.liquibase.contexts) is tenancy",
                        "ELIOO_TENANCY_ENABLED (elioo.tenancy.enabled) is false", "empty"));
    }

    @Test
    @DisplayName("tenancy with tenancy left unset is refused: the switch is off by default")
    void tenancyWithTenancyUnsetRefused() {
        runner.withPropertyValues("ANALYTICS_MODE=tenancy")
                .run(context -> assertRefused(context.getStartupFailure(),
                        "ELIOO_TENANCY_ENABLED (elioo.tenancy.enabled) is false"));
    }

    @Test
    @DisplayName("single with tenancy on is refused, naming both switches: the tables have no tenant column")
    void singleWithTenancyOnRefused() {
        runner.withPropertyValues("ANALYTICS_MODE=single", "elioo.tenancy.enabled=true")
                .run(context -> assertRefused(context.getStartupFailure(),
                        "ANALYTICS_MODE (spring.liquibase.contexts) is single",
                        "ELIOO_TENANCY_ENABLED (elioo.tenancy.enabled) is true", "no tenant column"));
    }

    @Test
    @DisplayName("a mode other than single or tenancy is refused, blank included, without echoing it")
    void unknownModeRefused() {
        runner.withPropertyValues("ANALYTICS_MODE=multi", "elioo.tenancy.enabled=true")
                .run(context -> {
                    assertRefused(context.getStartupFailure(), "must be single or tenancy");
                    assertThat(rootCauseOf(context.getStartupFailure())).hasMessageNotContaining("multi");
                });
        runner.withPropertyValues("ANALYTICS_MODE=", "elioo.tenancy.enabled=false")
                .run(context -> assertRefused(context.getStartupFailure(), "must be single or tenancy"));
    }

    @Test
    @DisplayName("a migrate run is not checked: it has no tenancy layer and applies ANALYTICS_MODE's changesets")
    void migrateRunNotChecked() {
        runner.withPropertyValues("ANALYTICS_MODE=tenancy", "elioo.tenancy.enabled=false", "elioo.migrate=deploy")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AnalyticsModeCheck.class));
    }

    /** analytics.properties as the service imports it: spring.liquibase.contexts=${ANALYTICS_MODE:...}. */
    private static void importAnalyticsProperties(ConfigurableApplicationContext context) {
        try {
            context.getEnvironment().getPropertySources()
                    .addLast(new ResourcePropertySource("classpath:analytics.properties"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void assertRefused(Throwable failure, String... naming) {
        assertThat(failure).isNotNull();
        assertThat(rootCauseOf(failure))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Analytics cannot start (P52)")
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
