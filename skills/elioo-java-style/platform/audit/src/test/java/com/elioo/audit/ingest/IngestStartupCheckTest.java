package com.elioo.audit.ingest;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.audit.RunMode;

/** Audit topics listed with messaging off would consume nothing, silently: the service refuses to start. */
@DisplayName("IngestStartupCheck")
class IngestStartupCheckTest {

    private static final List<String> TOPICS = List.of("appointment.audit.v1");

    @Test
    @DisplayName("a service run with audit topics and messaging off refuses to start, naming both settings")
    void topicsWithoutMessagingRefused() {
        assertThatThrownBy(() -> new IngestStartupCheck(TOPICS, false, RunMode.SERVICE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AUDIT_TOPICS")
                .hasMessageContaining("elioo.audit.topics")
                .hasMessageContaining("MESSAGING_ENABLED")
                .hasMessageContaining("elioo.messaging.enabled");
    }

    @Test
    @DisplayName("topics with messaging on, no topics, or a one-shot run (which never consumes) start")
    void otherCombinationsStart() {
        assertThatCode(() -> new IngestStartupCheck(TOPICS, true, RunMode.SERVICE)).doesNotThrowAnyException();
        assertThatCode(() -> new IngestStartupCheck(List.of(), false, RunMode.SERVICE)).doesNotThrowAnyException();
        assertThatCode(() -> new IngestStartupCheck(List.of(" "), false, RunMode.SERVICE)).doesNotThrowAnyException();
        assertThatCode(() -> new IngestStartupCheck(TOPICS, false, RunMode.MIGRATE)).doesNotThrowAnyException();
    }
}
