package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * {@link MessagingOffWarning} (P50, GUIDE §16): a service carrying the messaging layer with
 * {@code elioo.messaging.enabled=false} says so once at start-up, so a publisher whose outbox fills
 * while nothing is sent is not silent; with messaging on it says nothing.
 */
@DisplayName("MessagingOffWarning")
class MessagingOffWarningTest {

    private final Logger warningLog = (Logger) LoggerFactory.getLogger(MessagingOffWarning.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void capture() {
        logged.start();
        warningLog.addAppender(logged);
    }

    @AfterEach
    void release() {
        warningLog.detachAppender(logged);
    }

    private static MessagingProperties properties(boolean enabled, boolean relayEnabled) {
        return new MessagingProperties(enabled, "kit.outbox_event", new MessagingProperties.Relay(relayEnabled,
                Duration.ofMillis(200), 500, null, Duration.ofDays(7), Duration.ofHours(1)), null);
    }

    @Test
    @DisplayName("a publisher with messaging off warns once at start-up: outbox rows are kept, nothing is sent")
    void publisherWithMessagingOffWarns() {
        new MessagingOffWarning(properties(false, true)).afterSingletonsInstantiated();

        assertThat(logged.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage())
                    .contains("elioo.messaging.enabled=false", "outbox rows are kept, nothing is sent");
        });
    }

    @Test
    @DisplayName("a consume-only service with messaging off warns once at start-up that no listener starts")
    void consumerWithMessagingOffWarns() {
        new MessagingOffWarning(properties(false, false)).afterSingletonsInstantiated();

        assertThat(logged.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage())
                    .contains("elioo.messaging.enabled=false", "no listener starts")
                    .doesNotContain("outbox");
        });
    }

    @Test
    @DisplayName("with messaging on it says nothing")
    void messagingOnSaysNothing() {
        new MessagingOffWarning(properties(true, true)).afterSingletonsInstantiated();

        assertThat(logged.list).isEmpty();
    }
}
