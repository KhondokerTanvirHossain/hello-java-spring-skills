package {{root}}.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.support.GenericApplicationContext;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * {@link RepublishRunner} on the reactive stack (P50, spec §5.3): without
 * {@code elioo.messaging.republish} it does nothing; with it, it runs that topic's republisher,
 * logs the count, closes the context and exits with 0; an unknown topic exits with 2 and names the
 * known ones. The exit is recorded here, never {@code System.exit}. The servlet stack's test of the
 * same name asks the same questions and expects the same answers.
 */
@DisplayName("RepublishRunner on the reactive stack")
class RepublishRunnerTest {

    private static final String PATIENTS = "kit.patient.v1";
    private static final String APPOINTMENTS = "kit.appointment.v1";
    private static final long EXIT_WAIT_SECONDS = 10;

    private final Logger runnerLog = (Logger) LoggerFactory.getLogger(RepublishRunner.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final CompletableFuture<Integer> exited = new CompletableFuture<>();
    private final AtomicInteger exits = new AtomicInteger();
    private final GenericApplicationContext context = new GenericApplicationContext();

    @BeforeEach
    void setUp() {
        context.refresh();
        logged.start();
        runnerLog.addAppender(logged);
    }

    @AfterEach
    void tearDown() {
        runnerLog.detachAppender(logged);
        context.close();
    }

    private static MessagingProperties republishing(String topic) {
        return new MessagingProperties(true, "kit.outbox_event",
                new MessagingProperties.Relay(true, Duration.ofMillis(200), 500, null, Duration.ofDays(7),
                        Duration.ofHours(1)), topic);
    }

    private RepublishRunner runner(String topic, Republisher... republishers) {
        return new RepublishRunner(republishing(topic), List.of(republishers), context, code -> {
            exits.incrementAndGet();
            exited.complete(code);
        });
    }

    /** The exit code, once the runner has exited. */
    private int exitCode() throws Exception {
        return exited.get(EXIT_WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private List<String> lines(Level level) {
        return logged.list.stream().filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    /**
     * A topic's republisher that counts its subscriptions and emits {@code count} later, on another
     * thread, as a database's answer arrives; or fails.
     */
    private static final class CountingRepublisher implements Republisher {

        private final String topic;
        private final long count;
        private final RuntimeException failure;
        private final AtomicInteger runs = new AtomicInteger();

        CountingRepublisher(String topic, long count) {
            this(topic, count, null);
        }

        CountingRepublisher(String topic, long count, RuntimeException failure) {
            this.topic = topic;
            this.count = count;
            this.failure = failure;
        }

        @Override
        public String topic() {
            return topic;
        }

        @Override
        public Mono<Long> republishAll() {
            return Mono.defer(() -> {
                runs.incrementAndGet();
                return failure == null ? Mono.just(count) : Mono.<Long>error(failure);
            }).delayElement(Duration.ofMillis(20), Schedulers.parallel());
        }

        int runs() {
            return runs.get();
        }
    }

    @Test
    @DisplayName("without elioo.messaging.republish nothing runs, nothing exits and the context stays open")
    void noRepublishDoesNothing() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);

        runner(null, patients).run(new DefaultApplicationArguments());
        runner("  ", patients).run(new DefaultApplicationArguments());

        assertThat(patients.runs()).isZero();
        assertThat(exits).hasValue(0);
        assertThat(context.isActive()).isTrue();
        assertThat(logged.list).isEmpty();
    }

    @Test
    @DisplayName("the topic's republisher runs once, the count is logged, the context closes and the exit is 0")
    void runsTheMatchingRepublisherThenExitsWith0() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);
        CountingRepublisher appointments = new CountingRepublisher(APPOINTMENTS, 7);

        runner(PATIENTS, appointments, patients).run(new DefaultApplicationArguments());

        assertThat(exitCode()).isZero();
        assertThat(exits).hasValue(1);
        assertThat(patients.runs()).isEqualTo(1);
        assertThat(appointments.runs()).isZero();
        assertThat(lines(Level.INFO)).containsExactly("Republished: topic=" + PATIENTS + ", count=3");
        assertThat(context.isActive()).isFalse();
    }

    @Test
    @DisplayName("an unknown topic logs ERROR naming it and the known topics, closes the context and exits with 2")
    void unknownTopicExitsWith2NamingKnownTopics() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);
        CountingRepublisher appointments = new CountingRepublisher(APPOINTMENTS, 7);

        runner("kit.missing.v1", patients, appointments).run(new DefaultApplicationArguments());

        assertThat(exitCode()).isEqualTo(2);
        assertThat(patients.runs()).isZero();
        assertThat(appointments.runs()).isZero();
        assertThat(lines(Level.ERROR)).singleElement().satisfies(line -> assertThat(line)
                .contains("kit.missing.v1").contains(PATIENTS).contains(APPOINTMENTS));
        assertThat(context.isActive()).isFalse();
    }

    @Test
    @DisplayName("a republish that fails logs ERROR by the error's class, never its message, and exits with 1")
    void failedRepublishExitsWith1() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 0,
                new IllegalStateException("row 42 of jane@example.org"));

        runner(PATIENTS, patients).run(new DefaultApplicationArguments());

        assertThat(exitCode()).isEqualTo(1);
        assertThat(lines(Level.ERROR)).singleElement().satisfies(line -> assertThat(line)
                .contains(PATIENTS).contains("IllegalStateException").doesNotContain("jane@example.org"));
        assertThat(context.isActive()).isFalse();
    }

    @Test
    @DisplayName("two republishers of one topic are refused at start-up")
    void twoRepublishersOfOneTopicAreRefused() {
        assertThatThrownBy(() -> runner(PATIENTS, new CountingRepublisher(PATIENTS, 1),
                new CountingRepublisher(PATIENTS, 2)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(PATIENTS);
    }
}
