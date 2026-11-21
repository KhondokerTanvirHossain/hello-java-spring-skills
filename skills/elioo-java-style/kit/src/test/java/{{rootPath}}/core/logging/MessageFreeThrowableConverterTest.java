package {{root}}.core.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;

/** Stack traces without messages (GUIDE §7, decided: D17): a message can carry a row's values. */
@DisplayName("MessageFreeThrowableConverter")
class MessageFreeThrowableConverterTest {

    private static final String MOBILE = "01700000001";

    private final MessageFreeThrowableConverter converter = new MessageFreeThrowableConverter();
    private final Logger logger = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger("test");

    @BeforeEach
    void start() {
        converter.start();
    }

    private String convert(Throwable throwable) {
        return converter.convert(new LoggingEvent(Logger.class.getName(), logger, Level.ERROR, "failed", throwable, null));
    }

    @Test
    @DisplayName("prints the class and the frames, never the message")
    void printsClassAndFramesWithoutMessage() {
        String out = convert(new IllegalStateException("Key (mobile)=(" + MOBILE + ")"));

        assertThat(out).contains("java.lang.IllegalStateException").contains("\tat ");
        assertThat(out).doesNotContain(MOBILE).doesNotContain("Key (mobile)");
    }

    @Test
    @DisplayName("causes and suppressed exceptions lose their messages too")
    void causesAndSuppressedLoseMessagesToo() {
        IllegalArgumentException cause = new IllegalArgumentException("cause " + MOBILE);
        RuntimeException top = new RuntimeException("top " + MOBILE, cause);
        top.addSuppressed(new IllegalStateException("suppressed " + MOBILE));

        String out = convert(top);

        assertThat(out).contains("Caused by: java.lang.IllegalArgumentException")
                .contains("Suppressed: java.lang.IllegalStateException")
                .doesNotContain(MOBILE);
    }

    @Test
    @DisplayName("a cyclic cause chain terminates and names each class")
    void cyclicCauseTerminates() {
        IllegalStateException first = new IllegalStateException("first " + MOBILE);
        IllegalArgumentException second = new IllegalArgumentException("second " + MOBILE, first);
        first.initCause(second);

        String out = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> convert(first));

        assertThat(out).contains("java.lang.IllegalStateException").contains("java.lang.IllegalArgumentException")
                .doesNotContain(MOBILE);
    }

    @Test
    @DisplayName("a line without an exception prints nothing")
    void noThrowablePrintsNothing() {
        assertThat(convert(null)).isEmpty();
    }
}
