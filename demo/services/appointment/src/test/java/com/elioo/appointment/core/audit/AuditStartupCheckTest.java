package com.elioo.appointment.core.audit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Audit needs messaging (P46), on the reactive stack: the audit events ride the outbox, so a service
 * that turns audit on with messaging off does not start. With audit off there is no
 * {@code AuditOutbox} bean at all. The servlet stack's test of the same name asks the same questions
 * and expects the same answers.
 */
@DisplayName("AuditStartupCheck on the reactive stack")
class AuditStartupCheckTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AuditConfig.class)
            .withPropertyValues(
                    "elioo.messaging.outbox-table=kit.outbox_event",
                    "elioo.audit.topic=kit.audit.v1",
                    "elioo.audit.service-version=1.0.0");

    @Test
    @DisplayName("audit on with messaging off refuses start-up, naming both properties")
    void auditWithoutMessagingRefusesStartup() {
        runner.withPropertyValues("elioo.audit.enabled=true", "elioo.messaging.enabled=false")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootCauseOf(context.getStartupFailure()))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("elioo.audit.enabled")
                            .hasMessageContaining("elioo.messaging.enabled");
                });
    }

    @Test
    @DisplayName("audit off starts with messaging on or off")
    void auditOffNeedsNoMessaging() {
        runner.withPropertyValues("elioo.audit.enabled=false", "elioo.messaging.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(AuditStartupCheck.class));
        runner.withPropertyValues("elioo.audit.enabled=false", "elioo.messaging.enabled=true")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(AuditStartupCheck.class));
    }

    @Test
    @DisplayName("audit off has no AuditOutbox and no event factory")
    void auditOffHasNoOutboxBean() {
        runner.withPropertyValues("elioo.audit.enabled=false", "elioo.messaging.enabled=true")
                .run(context -> assertThat(context)
                        .doesNotHaveBean(AuditOutbox.class)
                        .doesNotHaveBean(AuditEventFactory.class));
    }

    private static Throwable rootCauseOf(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
