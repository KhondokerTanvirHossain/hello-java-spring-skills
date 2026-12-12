package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.support.GenericApplicationContext;

import com.elioo.appointment.core.security.TenantContext;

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
 *
 * <p>On this stack the republish ends after start-up has: the runner is registered in the context,
 * as the service registers it, and gets the context's own events; the test publishes the ready
 * event, as {@link SpringApplication} does once the runners have returned.
 */
@DisplayName("RepublishRunner on the reactive stack")
class RepublishRunnerTest {

    private static final String PATIENTS = "kit.patient.v1";
    private static final String APPOINTMENTS = "kit.appointment.v1";
    private static final long EXIT_WAIT_SECONDS = 10;
    /** How long a test watches for an exit that must not come. */
    private static final long NO_EXIT_MILLIS = 300;
    private static final String THREAD_NAME = "elioo-republish";

    private final Logger runnerLog = (Logger) LoggerFactory.getLogger(RepublishRunner.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final CompletableFuture<Integer> exited = new CompletableFuture<>();
    private final AtomicInteger exits = new AtomicInteger();
    private final GenericApplicationContext context = new GenericApplicationContext();
    private final AtomicInteger runners = new AtomicInteger();
    private final AtomicInteger registered = new AtomicInteger();

    @BeforeEach
    void setUp() {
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

    /** A runner, registered in the context as the service registers it; the test refreshes the context. */
    private RepublishRunner runner(String topic, Republisher... republishers) {
        for (Republisher republisher : republishers) {
            context.getBeanFactory().registerSingleton("republisher" + registered.incrementAndGet(), republisher);
        }
        ObjectProvider<Republisher> beans = context.getBeanFactory().getBeanProvider(Republisher.class);
        RepublishRunner runner = new RepublishRunner(republishing(topic), beans,
                context.getBeanFactory().getBeanProvider(RepublishTenants.class), context, code -> {
            exits.incrementAndGet();
            exited.complete(code);
        });
        context.getBeanFactory().registerSingleton("republishRunner" + runners.incrementAndGet(), runner);
        return runner;
    }

    /** Start-up has finished: what {@link SpringApplication} publishes after the runners. */
    private void ready() {
        if (context.isActive()) {
            context.publishEvent(new ApplicationReadyEvent(new SpringApplication(), new String[0], context,
                    Duration.ZERO));
        }
    }

    private static List<Thread> republishThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> THREAD_NAME.equals(thread.getName()) && thread.isAlive()).toList();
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
     * A topic's republisher that counts its subscriptions and emits {@code count}, or fails: later,
     * on another thread, as a database's answer arrives, or at once.
     */
    private static final class CountingRepublisher implements Republisher {

        private final String topic;
        private final long count;
        private final RuntimeException failure;
        private final Duration delay;
        private final AtomicInteger runs = new AtomicInteger();
        private final List<String> tenants = new CopyOnWriteArrayList<>();

        CountingRepublisher(String topic, long count) {
            this(topic, count, null, Duration.ofMillis(20));
        }

        CountingRepublisher(String topic, long count, RuntimeException failure) {
            this(topic, count, failure, Duration.ofMillis(20));
        }

        CountingRepublisher(String topic, long count, RuntimeException failure, Duration delay) {
            this.topic = topic;
            this.count = count;
            this.failure = failure;
            this.delay = delay;
        }

        @Override
        public String topic() {
            return topic;
        }

        @Override
        public Mono<Long> republishAll() {
            Mono<Long> answer = TenantContext.current().flatMap(tenant -> {
                runs.incrementAndGet();
                tenants.add(tenant.orElse("none"));
                return failure == null ? Mono.just(count) : Mono.<Long>error(failure);
            });
            return delay.isZero() ? answer : answer.delayElement(delay, Schedulers.parallel());
        }

        int runs() {
            return runs.get();
        }

        /** The tenant in the subscriber's context at each run, {@code none} for no tenant. */
        List<String> tenants() {
            return tenants;
        }
    }

    @Test
    @DisplayName("without elioo.messaging.republish nothing runs, nothing exits and the context stays open")
    void noRepublishDoesNothing() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);
        RepublishRunner none = runner(null, patients);
        RepublishRunner blank = runner("  ");
        context.refresh();

        none.run(new DefaultApplicationArguments());
        blank.run(new DefaultApplicationArguments());
        ready();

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
        RepublishRunner runner = runner(PATIENTS, appointments, patients);
        context.refresh();

        runner.run(new DefaultApplicationArguments());
        ready();

        assertThat(exitCode()).isZero();
        assertThat(exits).hasValue(1);
        assertThat(patients.runs()).isEqualTo(1);
        assertThat(patients.tenants()).containsExactly("none");
        assertThat(appointments.runs()).isZero();
        assertThat(lines(Level.INFO)).containsExactly("Republished: topic=" + PATIENTS + ", count=3");
        assertThat(context.isActive()).isFalse();
    }

    @Test
    @DisplayName("an unknown topic logs ERROR naming it and the known topics, closes the context and exits with 2")
    void unknownTopicExitsWith2NamingKnownTopics() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);
        CountingRepublisher appointments = new CountingRepublisher(APPOINTMENTS, 7);

        RepublishRunner runner = runner("kit.missing.v1", patients, appointments);
        context.refresh();

        runner.run(new DefaultApplicationArguments());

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

        RepublishRunner runner = runner(PATIENTS, patients);
        context.refresh();

        runner.run(new DefaultApplicationArguments());
        ready();

        assertThat(exitCode()).isEqualTo(1);
        assertThat(lines(Level.ERROR)).singleElement().satisfies(line -> assertThat(line)
                .contains(PATIENTS).contains("IllegalStateException").doesNotContain("jane@example.org"));
        assertThat(context.isActive()).isFalse();
    }

    @Test
    @DisplayName("a republish done at once still exits only after start-up has, from a thread that keeps the JVM alive")
    void exitsOnlyAfterStartUpHasFinished() throws Exception {
        CountingRepublisher empty = new CountingRepublisher(PATIENTS, 0, null, Duration.ZERO);
        RepublishRunner runner = runner(PATIENTS, empty);
        context.refresh();

        runner.run(new DefaultApplicationArguments());

        assertThatThrownBy(() -> exited.get(NO_EXIT_MILLIS, TimeUnit.MILLISECONDS))
                .isInstanceOf(TimeoutException.class);
        assertThat(context.isActive()).isTrue();
        assertThat(empty.runs()).isEqualTo(1);
        assertThat(republishThreads()).singleElement().satisfies(thread -> assertThat(thread.isDaemon()).isFalse());

        ready();

        assertThat(exitCode()).isZero();
        assertThat(exits).hasValue(1);
        assertThat(lines(Level.INFO)).containsExactly("Republished: topic=" + PATIENTS + ", count=0");
        assertThat(context.isActive()).isFalse();
    }

    @Test
    @DisplayName("a start-up that fails after the runner ends the wait: no exit of its own, no thread left")
    void failedStartUpEndsTheWaitWithoutExiting() throws Exception {
        CountingRepublisher empty = new CountingRepublisher(PATIENTS, 0, null, Duration.ZERO);
        RepublishRunner runner = runner(PATIENTS, empty);
        context.refresh();

        runner.run(new DefaultApplicationArguments());
        context.close();

        await().atMost(Duration.ofSeconds(EXIT_WAIT_SECONDS)).until(() -> republishThreads().isEmpty());
        assertThat(exits).hasValue(0);
    }

    @Test
    @DisplayName("no republisher is made until a run republishes: not with the runner, not in a plain run")
    void takesNoRepublisherUntilARunRepublishes() throws Exception {
        AtomicInteger made = new AtomicInteger();
        context.registerBean("lazyRepublisher", Republisher.class, () -> {
            made.incrementAndGet();
            return new CountingRepublisher(PATIENTS, 3);
        }, definition -> definition.setLazyInit(true));
        RepublishRunner plain = runner(null);
        RepublishRunner republishing = runner(PATIENTS);
        context.refresh();

        plain.run(new DefaultApplicationArguments());

        assertThat(made).hasValue(0);

        republishing.run(new DefaultApplicationArguments());
        ready();

        assertThat(exitCode()).isZero();
        assertThat(made).hasValue(1);
    }

    @Test
    @DisplayName("two republishers of one topic fail the run at its start: nothing runs, no exit of its own")
    void twoRepublishersOfOneTopicAreRefused() {
        CountingRepublisher first = new CountingRepublisher(PATIENTS, 1);
        CountingRepublisher second = new CountingRepublisher(PATIENTS, 2);
        RepublishRunner runner = runner(PATIENTS, first, second);
        context.refresh();

        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(PATIENTS);
        assertThat(first.runs() + second.runs()).isZero();
        assertThat(exits).hasValue(0);
    }

    @Test
    @DisplayName("with tenants (P51): the republisher runs once per tenant, in that tenant, in order; the counts add up")
    void runsOncePerTenantInsideIt() throws Exception {
        RepublishTenants tenants = () -> List.of("alpha", "beta");
        context.getBeanFactory().registerSingleton("republishTenants", tenants);
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);
        RepublishRunner runner = runner(PATIENTS, patients);
        context.refresh();

        runner.run(new DefaultApplicationArguments());
        ready();

        assertThat(exitCode()).isZero();
        assertThat(patients.tenants()).containsExactly("alpha", "beta");
        assertThat(lines(Level.INFO)).containsExactly(
                "Republished: topic=" + PATIENTS + ", tenant=alpha, count=3",
                "Republished: topic=" + PATIENTS + ", tenant=beta, count=3",
                "Republished: topic=" + PATIENTS + ", count=6");
    }

    @Test
    @DisplayName("tenants that cannot be listed (the directory not read in time) fail the republish: ERROR by class, exit 1")
    void tenantsNotListedExitsWith1() throws Exception {
        RepublishTenants notCaughtUp = () -> {
            throw new IllegalStateException("not caught up");
        };
        context.getBeanFactory().registerSingleton("republishTenants", notCaughtUp);
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);
        RepublishRunner runner = runner(PATIENTS, patients);
        context.refresh();

        runner.run(new DefaultApplicationArguments());
        ready();

        assertThat(exitCode()).isEqualTo(1);
        assertThat(patients.runs()).isZero();
        assertThat(lines(Level.ERROR)).singleElement().asString().contains(PATIENTS, "IllegalStateException");
    }
}
