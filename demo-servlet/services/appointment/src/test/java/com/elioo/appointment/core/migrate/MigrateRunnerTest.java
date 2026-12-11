package com.elioo.appointment.core.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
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

/**
 * {@link MigrateRunner} (P51): deploy exits with the plan's code; watch without tenancy is a usage
 * error (2); no mode does nothing. The exit is recorded here, never {@code System.exit}.
 */
@DisplayName("MigrateRunner")
class MigrateRunnerTest {

    private final Logger runnerLog = (Logger) LoggerFactory.getLogger(MigrateRunner.class);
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

    /** A plan that answers a code, and counts its deploys and watches. */
    private static final class StubPlan implements MigrationPlan {
        private final int code;
        private final boolean watches;
        final AtomicInteger deploys = new AtomicInteger();
        final AtomicInteger watched = new AtomicInteger();

        StubPlan(int code, boolean watches) {
            this.code = code;
            this.watches = watches;
        }

        @Override
        public int deploy() {
            deploys.incrementAndGet();
            return code;
        }

        @Override
        public boolean watches() {
            return watches;
        }

        @Override
        public void watch() {
            watched.incrementAndGet();
        }
    }

    private MigrateRunner runner(String mode, MigrationPlan plan) {
        MigrateProperties properties = new MigrateProperties(mode, "migrator", "secret", 4, Duration.ofMinutes(5),
                Duration.ofSeconds(60));
        return new MigrateRunner(properties, plan, context, exits::add);
    }

    private void run(MigrateRunner runner) throws Exception {
        runner.run(new DefaultApplicationArguments());
    }

    @Test
    @DisplayName("deploy exits with the plan's code, 0 or 1, and never watches")
    void deployExitsWithThePlansCode() throws Exception {
        StubPlan ok = new StubPlan(0, true);
        run(runner("deploy", ok));
        StubPlan failed = new StubPlan(1, true);
        run(runner("deploy", failed));

        assertThat(exits).containsExactly(0, 1);
        assertThat(ok.deploys).hasValue(1);
        assertThat(ok.watched).hasValue(0);
        assertThat(failed.deploys).hasValue(1);
    }

    @Test
    @DisplayName("watch on a plan that cannot watch is a usage error: ERROR and exit 2, nothing deployed")
    void watchWithoutTenancyExits2() throws Exception {
        StubPlan plan = new StubPlan(0, false);

        run(runner("watch", plan));

        assertThat(exits).containsExactly(2);
        assertThat(plan.deploys).hasValue(0);
        assertThat(logged.list).filteredOn(event -> event.getLevel() == Level.ERROR)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("elioo.migrate=watch needs tenancy");
    }

    @Test
    @DisplayName("watch deploys, then watches; a failed deploy exits 1 and never watches")
    void watchDeploysThenWatches() throws Exception {
        StubPlan ok = new StubPlan(0, true);
        run(runner("watch", ok));
        StubPlan failed = new StubPlan(1, true);
        run(runner("watch", failed));

        assertThat(ok.deploys).hasValue(1);
        assertThat(ok.watched).hasValue(1);
        assertThat(failed.deploys).hasValue(1);
        assertThat(failed.watched).hasValue(0);
        assertThat(exits).containsExactly(1);
    }

    @Test
    @DisplayName("an unknown mode is a usage error: exit 2, no deploy, the value is not logged")
    void unknownModeExits2() throws Exception {
        StubPlan plan = new StubPlan(0, true);

        run(runner("rollback", plan));

        assertThat(exits).containsExactly(2);
        assertThat(plan.deploys).hasValue(0);
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(message -> message.contains("rollback"));
    }

    @Test
    @DisplayName("without elioo.migrate it does nothing")
    void noModeDoesNothing() throws Exception {
        StubPlan plan = new StubPlan(0, true);

        run(runner("", plan));
        run(runner(null, plan));

        assertThat(exits).isEmpty();
        assertThat(plan.deploys).hasValue(0);
        assertThat(context.isActive()).isTrue();
    }
}
