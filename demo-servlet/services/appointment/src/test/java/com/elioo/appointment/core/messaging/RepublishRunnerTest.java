package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.support.GenericApplicationContext;

import com.elioo.appointment.core.security.TenantContext;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * {@link RepublishRunner} on the servlet stack (P50, spec §5.3): without
 * {@code elioo.messaging.republish} it does nothing; with it, it runs that topic's republisher,
 * logs the count, closes the context and exits with 0; an unknown topic exits with 2 and names the
 * known ones. The exit is recorded here, never {@code System.exit}. The reactive stack's test of
 * the same name asks the same questions and expects the same answers.
 */
@DisplayName("RepublishRunner on the servlet stack")
class RepublishRunnerTest {

    private static final String PATIENTS = "kit.patient.v1";
    private static final String APPOINTMENTS = "kit.appointment.v1";

    private final Logger runnerLog = (Logger) LoggerFactory.getLogger(RepublishRunner.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final List<Integer> exits = new CopyOnWriteArrayList<>();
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

    private final AtomicInteger registered = new AtomicInteger();

    /** A runner over the context's {@link Republisher} beans, as the service makes it. */
    private RepublishRunner runner(String topic, Republisher... republishers) {
        for (Republisher republisher : republishers) {
            context.getBeanFactory().registerSingleton("republisher" + registered.incrementAndGet(), republisher);
        }
        ObjectProvider<Republisher> beans = context.getBeanFactory().getBeanProvider(Republisher.class);
        return new RepublishRunner(republishing(topic), beans,
                context.getBeanFactory().getBeanProvider(RepublishTenants.class), context, exits::add);
    }

    private List<String> lines(Level level) {
        return logged.list.stream().filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** A topic's republisher that counts its runs and answers {@code count}, or throws. */
    private static final class CountingRepublisher implements Republisher {

        private final String topic;
        private final long count;
        private final RuntimeException failure;
        private final AtomicInteger runs = new AtomicInteger();
        private final List<String> tenants = new CopyOnWriteArrayList<>();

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
        public long republishAll() {
            runs.incrementAndGet();
            tenants.add(TenantContext.current().orElse("none"));
            if (failure != null) {
                throw failure;
            }
            return count;
        }

        int runs() {
            return runs.get();
        }

        /** The tenant bound at each run, {@code none} for no tenant. */
        List<String> tenants() {
            return tenants;
        }
    }

    @Test
    @DisplayName("without elioo.messaging.republish nothing runs, nothing exits and the context stays open")
    void noRepublishDoesNothing() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);

        runner(null, patients).run(new DefaultApplicationArguments());
        runner("  ").run(new DefaultApplicationArguments());

        assertThat(patients.runs()).isZero();
        assertThat(exits).isEmpty();
        assertThat(context.isActive()).isTrue();
        assertThat(logged.list).isEmpty();
    }

    @Test
    @DisplayName("the topic's republisher runs once, the count is logged, the context closes and the exit is 0")
    void runsTheMatchingRepublisherThenExitsWith0() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);
        CountingRepublisher appointments = new CountingRepublisher(APPOINTMENTS, 7);

        runner(PATIENTS, appointments, patients).run(new DefaultApplicationArguments());

        assertThat(patients.runs()).isEqualTo(1);
        assertThat(patients.tenants()).containsExactly("none");
        assertThat(appointments.runs()).isZero();
        assertThat(lines(Level.INFO)).containsExactly("Republished: topic=" + PATIENTS + ", count=3");
        assertThat(context.isActive()).isFalse();
        assertThat(exits).containsExactly(0);
    }

    @Test
    @DisplayName("an unknown topic logs ERROR naming it and the known topics, closes the context and exits with 2")
    void unknownTopicExitsWith2NamingKnownTopics() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);
        CountingRepublisher appointments = new CountingRepublisher(APPOINTMENTS, 7);

        runner("kit.missing.v1", patients, appointments).run(new DefaultApplicationArguments());

        assertThat(patients.runs()).isZero();
        assertThat(appointments.runs()).isZero();
        assertThat(lines(Level.ERROR)).singleElement().satisfies(line -> assertThat(line)
                .contains("kit.missing.v1").contains(PATIENTS).contains(APPOINTMENTS));
        assertThat(context.isActive()).isFalse();
        assertThat(exits).containsExactly(2);
    }

    @Test
    @DisplayName("a republish that fails logs ERROR by the error's class, never its message, and exits with 1")
    void failedRepublishExitsWith1() throws Exception {
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 0,
                new IllegalStateException("row 42 of jane@example.org"));

        runner(PATIENTS, patients).run(new DefaultApplicationArguments());

        assertThat(lines(Level.ERROR)).singleElement().satisfies(line -> assertThat(line)
                .contains(PATIENTS).contains("IllegalStateException").doesNotContain("jane@example.org"));
        assertThat(context.isActive()).isFalse();
        assertThat(exits).containsExactly(1);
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
        plain.run(new DefaultApplicationArguments());

        assertThat(made).hasValue(0);

        republishing.run(new DefaultApplicationArguments());

        assertThat(made).hasValue(1);
        assertThat(exits).containsExactly(0);
    }

    @Test
    @DisplayName("two republishers of one topic fail the run at its start: nothing runs, no exit of its own")
    void twoRepublishersOfOneTopicAreRefused() {
        CountingRepublisher first = new CountingRepublisher(PATIENTS, 1);
        CountingRepublisher second = new CountingRepublisher(PATIENTS, 2);
        RepublishRunner runner = runner(PATIENTS, first, second);

        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(PATIENTS);
        assertThat(first.runs() + second.runs()).isZero();
        assertThat(exits).isEmpty();
    }

    @Test
    @DisplayName("with tenants (P51): the republisher runs once per tenant, in that tenant, in order; the counts add up")
    void runsOncePerTenantInsideIt() throws Exception {
        RepublishTenants tenants = () -> List.of("alpha", "beta");
        context.getBeanFactory().registerSingleton("republishTenants", tenants);
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);

        runner(PATIENTS, patients).run(new DefaultApplicationArguments());

        assertThat(patients.tenants()).containsExactly("alpha", "beta");
        assertThat(TenantContext.current()).as("no tenant left bound").isEmpty();
        assertThat(lines(Level.INFO)).containsExactly(
                "Republished: topic=" + PATIENTS + ", tenant=alpha, count=3",
                "Republished: topic=" + PATIENTS + ", tenant=beta, count=3",
                "Republished: topic=" + PATIENTS + ", count=6");
        assertThat(exits).containsExactly(0);
    }

    @Test
    @DisplayName("tenants that cannot be listed (the directory not read in time) fail the republish: ERROR by class, exit 1")
    void tenantsNotListedExitsWith1() throws Exception {
        RepublishTenants notCaughtUp = () -> {
            throw new IllegalStateException("not caught up");
        };
        context.getBeanFactory().registerSingleton("republishTenants", notCaughtUp);
        CountingRepublisher patients = new CountingRepublisher(PATIENTS, 3);

        runner(PATIENTS, patients).run(new DefaultApplicationArguments());

        assertThat(patients.runs()).isZero();
        assertThat(lines(Level.ERROR)).singleElement().asString().contains(PATIENTS, "IllegalStateException");
        assertThat(exits).containsExactly(1);
    }
}
