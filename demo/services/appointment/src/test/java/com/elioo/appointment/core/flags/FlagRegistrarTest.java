package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** The registration schedule (spec §5.4): due at once, then once per interval; failures log once. */
@DisplayName("FlagRegistrar")
class FlagRegistrarTest {

    private static final Duration INTERVAL = Duration.ofHours(24);
    private static final FlagRegistration DOCUMENT = new FlagRegistration("meds",
            List.of(new FlagRegistration.Route("route.GET./api/v1/meds/a", true)), List.of());

    /** A clock the test moves. */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-04T10:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MutableClock clock = new MutableClock();
    private final Logger registrarLog = (Logger) LoggerFactory.getLogger(FlagRegistrar.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void capture() {
        logged.start();
        registrarLog.addAppender(logged);
    }

    @AfterEach
    void release() {
        registrarLog.detachAppender(logged);
    }

    private FlagRegistrar registrar(String token) {
        return new FlagRegistrar(() -> DOCUMENT, token, INTERVAL, clock);
    }

    @Test
    @DisplayName("due right away, then once per interval after a success")
    void dueRightAwayThenOncePerInterval() {
        FlagRegistrar registrar = registrar("tok");
        assertThat(registrar.due()).isTrue();
        assertThat(registrar.registration()).isSameAs(DOCUMENT);
        assertThat(registrar.token()).isEqualTo("tok");

        registrar.succeeded();
        assertThat(registrar.due()).isFalse();
        clock.advance(INTERVAL.minusMillis(1));
        assertThat(registrar.due()).isFalse();
        clock.advance(Duration.ofMillis(1));
        assertThat(registrar.due()).isTrue();
        assertThat(logged.list).filteredOn(e -> e.getLevel() == Level.INFO)
                .singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                        .isEqualTo("Flags registered: routes=1, switches=0"));
    }

    @Test
    @DisplayName("a failure keeps it due, on every refresh until one succeeds")
    void failureKeepsItDue() {
        FlagRegistrar registrar = registrar("tok");

        registrar.failed(FlagSnapshotUpdater.FetchFailure.status(503));
        assertThat(registrar.due()).isTrue();
        clock.advance(Duration.ofSeconds(10));
        registrar.failed(FlagSnapshotUpdater.FetchFailure.status(503));
        assertThat(registrar.due()).isTrue();

        registrar.succeeded();
        assertThat(registrar.due()).isFalse();
    }

    @Test
    @DisplayName("three failures in a row make one WARN with the code only; a new run warns again")
    void oneWarnPerFailureRunWithTheCodeOnly() {
        FlagRegistrar registrar = registrar("tok");

        registrar.failed(FlagSnapshotUpdater.FetchFailure.status(500));
        registrar.failed(new IllegalStateException("BODY-MARKER from the server"));
        registrar.failed(FlagSnapshotUpdater.FetchFailure.status(500));

        assertThat(logged.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage())
                        .isEqualTo("Flag registration failing, retrying on the next refresh: error=HTTP_500"));
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(message -> message.contains("BODY-MARKER"));

        registrar.succeeded();
        registrar.failed(FlagSnapshotUpdater.FetchFailure.status(502));
        assertThat(logged.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(2);
    }

    @Test
    @DisplayName("without a token it is never due, and says so once")
    void noTokenNeverDueOneInfo() {
        FlagRegistrar blank = registrar(" ");
        FlagRegistrar none = registrar(null);

        assertThat(blank.due()).isFalse();
        assertThat(none.due()).isFalse();
        clock.advance(INTERVAL.multipliedBy(3));
        assertThat(blank.due()).isFalse();
        assertThat(logged.list).hasSize(2).allSatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.INFO);
            assertThat(e.getFormattedMessage())
                    .isEqualTo("Flag registration off: no elioo.flags.server.register-token");
        });
    }

    @Test
    @DisplayName("off() is never due and logs nothing")
    void offNeverDue() {
        FlagRegistrar off = FlagRegistrar.off();

        assertThat(off.due()).isFalse();
        assertThat(logged.list).isEmpty();
    }
}
