package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaOperations;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.json.JsonMapper;

/**
 * The export commands' reading thread (P51, R21): an {@link Error} there ends it, and the listener says so, by the
 * error's class only (D17), and no longer reports itself running, instead of a thread that died silently.
 */
@DisplayName("TenantCommandListener")
class TenantCommandListenerTest {

    private final Logger listenerLog = (Logger) LoggerFactory.getLogger(TenantCommandListener.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void captureLog() {
        logged.start();
        listenerLog.addAppender(logged);
    }

    @AfterEach
    void releaseLog() {
        listenerLog.detachAppender(logged);
    }

    @Test
    @DisplayName("an Error on the reading thread is logged by its class, and the listener is no longer running")
    @SuppressWarnings("unchecked")
    void errorOnTheReadingThreadStopsTheListener() throws InterruptedException {
        TenantExporter exporter = mock(TenantExporter.class);
        when(exporter.service()).thenReturn("meds");
        TenantCommandListener listener = new TenantCommandListener(Map.of(), "platform.tenant-command.v1",
                "platform.tenant-command-result.v1", new TenantDirectory(), exporter, null, mock(KafkaOperations.class),
                JsonMapper.builder().build(), Clock.systemUTC(), properties -> {
                    throw new NoClassDefFoundError("org/example/Secret");
                });

        listener.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (listener.isRunning() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }

        assertThat(listener.isRunning()).as("running after the reading thread died").isFalse();
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo("Tenant commands stopped: error=NoClassDefFoundError");
        });
        assertThat(logged.list).noneMatch(event -> event.getFormattedMessage().contains("Secret")
                || event.getThrowableProxy() != null);
    }
}
