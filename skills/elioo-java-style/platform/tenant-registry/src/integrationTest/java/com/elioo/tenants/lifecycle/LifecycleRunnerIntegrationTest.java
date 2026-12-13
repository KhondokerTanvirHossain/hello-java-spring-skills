package com.elioo.tenants.lifecycle;

import static com.elioo.tenants.tenant.TenantFixtures.slug;
import static com.elioo.tenants.tenant.TenantFixtures.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.support.RegistryDatabase;
import com.elioo.tenants.tenant.TenantStore;

import tools.jackson.databind.json.JsonMapper;

/** The engine against the registry's Postgres, with scripted steps and a clock the test moves: no sleeps. */
@DisplayName("LifecycleRunner")
class LifecycleRunnerIntegrationTest {

    private static final List<String> NAMES = List.of("one", "two", "three");

    private static DataSource dataSource;
    private static JdbcClient jdbc;
    private static TenantStore tenants;
    private static StepStore steps;
    private static JsonMapper mapper;
    private static final MovableClock CLOCK = new MovableClock();

    @BeforeAll
    static void connect() {
        dataSource = new DriverManagerDataSource(RegistryDatabase.POSTGRES.getJdbcUrl(), RegistryDatabase.RUNTIME,
                RegistryDatabase.RUNTIME_PASSWORD);
        jdbc = JdbcClient.create(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        mapper = JsonMapper.builder().build();
        tenants = new TenantStore(jdbc, tx, mapper, Clock.systemUTC());
        steps = new StepStore(jdbc, tx, mapper);
    }

    /** A step that does what the test says, per tenant, and remembers who it ran for and as which attempt. */
    private static final class Scripted implements LifecycleStep {
        private final String name;
        final List<String> calls = new ArrayList<>();
        final Map<String, Function<StepRun, StepResult>> behaviour = new HashMap<>();

        Scripted(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Process process() {
            return Process.PROVISION;
        }

        @Override
        public StepResult run(com.elioo.tenants.tenant.Tenant tenant, StepRun run) {
            calls.add(tenant.id() + "#" + run.attempt());
            return behaviour.getOrDefault(tenant.id(), r -> new StepResult.Done(null)).apply(run);
        }
    }

    private static final class Fixture {
        final Scripted one = new Scripted("one");
        final Scripted two = new Scripted("two");
        final Scripted three = new Scripted("three");
        final LifecycleRunner runner = new LifecycleRunner(steps, tenants, List.of(one, two, three), CLOCK);

        String newTenant() {
            String id = slug();
            tenants.insert(tenant(id));
            steps.start(id, Process.PROVISION, NAMES);
            return id;
        }

        List<String> allCalls() {
            List<String> all = new ArrayList<>(one.calls);
            all.addAll(two.calls);
            all.addAll(three.calls);
            return all;
        }
    }

    private static List<StepState> states(String id) {
        return steps.of(id).stream().map(StepRow::state).toList();
    }

    @Test
    @DisplayName("steps run in order, one a tick, and each is recorded done")
    void stepsRunInOrderAndRecordDone() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        assertThat(states(id)).containsExactly(StepState.PENDING, StepState.PENDING, StepState.PENDING);
        steps.start(id, Process.PROVISION, NAMES);
        assertThat(steps.of(id)).hasSize(3);
        assertThat(steps.of(id)).extracting(StepRow::position).containsExactly(0, 1, 2);

        f.runner.runDue(id);
        assertThat(states(id)).containsExactly(StepState.DONE, StepState.PENDING, StepState.PENDING);
        assertThat(steps.current(id, Process.PROVISION)).get().extracting(StepRow::step).isEqualTo("two");
        f.runner.runDue(id);
        f.runner.runDue(id);

        assertThat(states(id)).containsOnly(StepState.DONE);
        assertThat(steps.of(id)).allSatisfy(row -> {
            assertThat(row.attempt()).isEqualTo(1);
            assertThat(row.finishedAt()).isNotNull();
            assertThat(row.error()).isNull();
        });
        assertThat(steps.current(id, Process.PROVISION)).isEmpty();
        assertThat(f.one.calls).containsExactly(id + "#1");
        f.runner.runDue(id);
        assertThat(f.allCalls()).hasSize(3);
    }

    @Test
    @DisplayName("a failing step stops its process and keeps the error; later steps do not run")
    void failureStopsTheProcessAndRecordsTheError() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        f.two.behaviour.put(id, r -> {
            throw new StepFailedException("the database is unreachable");
        });

        f.runner.runDue(id);
        f.runner.runDue(id);
        f.runner.runDue(id);
        f.runner.runDue(id);

        assertThat(states(id)).containsExactly(StepState.DONE, StepState.FAILED, StepState.PENDING);
        StepRow failed = steps.of(id).get(1);
        assertThat(failed.error()).isEqualTo("StepFailedException: the database is unreachable");
        assertThat(failed.attempt()).isEqualTo(1);
        assertThat(f.two.calls).hasSize(1);
        assertThat(f.three.calls).isEmpty();
    }

    @Test
    @DisplayName("a retry resumes at the failed step: earlier steps are not run again and the attempt is 2")
    void retryResumesFromTheFailedStepOnly() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        f.two.behaviour.put(id, r -> {
            if (r.attempt() == 1) {
                throw new IllegalStateException("first time fails");
            }
            return new StepResult.Done(null);
        });
        f.runner.runDue(id);
        f.runner.runDue(id);
        assertThat(steps.retry(slug())).isFalse();

        assertThat(steps.retry(id)).isTrue();
        assertThat(steps.of(id).get(1).state()).isEqualTo(StepState.PENDING);
        assertThat(steps.of(id).get(1).attempt()).isEqualTo(1);
        assertThat(steps.retry(id)).isFalse();
        f.runner.runDue(id);
        f.runner.runDue(id);

        assertThat(states(id)).containsOnly(StepState.DONE);
        assertThat(f.one.calls).containsExactly(id + "#1");
        assertThat(f.two.calls).containsExactly(id + "#1", id + "#2");
        assertThat(steps.of(id).get(1).attempt()).isEqualTo(2);
        assertThat(steps.of(id).get(1).error()).isNull();
    }

    @Test
    @DisplayName("a waiting step is left alone until its time, then run again with its detail until it is done")
    void waitingStepIsPolledUntilDone() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        Instant due = CLOCK.instant().plus(Duration.ofMinutes(10));
        f.one.behaviour.put(id, r -> r.detail() == null
                ? new StepResult.Waiting(due, "a report", mapper.createObjectNode().put("sent", 3))
                : new StepResult.Done(mapper.createObjectNode().put("sent", r.detail().get("sent").asInt())));

        f.runner.runDue(id);
        assertThat(states(id).get(0)).isEqualTo(StepState.WAITING);
        assertThat(steps.of(id).get(0).waitingReason()).isEqualTo("a report");
        assertThat(steps.of(id).get(0).waitingUntil()).isNotNull();
        f.runner.runDue(id);
        f.runner.runDue(id);
        assertThat(f.one.calls).hasSize(1);
        assertThat(f.two.calls).isEmpty();

        CLOCK.advance(Duration.ofMinutes(11));
        f.runner.runDue(id);
        assertThat(states(id).get(0)).isEqualTo(StepState.DONE);
        assertThat(steps.of(id).get(0).attempt()).isEqualTo(1);
        assertThat(steps.of(id).get(0).detail().get("sent").asInt()).isEqualTo(3);
        assertThat(f.one.calls).containsExactly(id + "#1", id + "#1");

        // wake: a waiting step goes back to pending at once
        String other = f.newTenant();
        f.one.behaviour.put(other, r -> new StepResult.Waiting(CLOCK.instant().plus(Duration.ofDays(1)), "grace", null));
        f.runner.runDue(other);
        assertThat(states(other).get(0)).isEqualTo(StepState.WAITING);
        f.one.behaviour.remove(other);
        steps.wake(other, Process.PROVISION, "one");
        assertThat(states(other).get(0)).isEqualTo(StepState.PENDING);
        f.runner.runDue(other);
        assertThat(states(other).get(0)).isEqualTo(StepState.DONE);
    }

    @Test
    @DisplayName("a skipped step is passed and the next one runs")
    void skippedStepIsPassed() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        f.two.behaviour.put(id, r -> new StepResult.Skipped("not needed for this tenant"));

        f.runner.runDue(id);
        f.runner.runDue(id);
        f.runner.runDue(id);

        assertThat(states(id)).containsExactly(StepState.DONE, StepState.SKIPPED, StepState.DONE);
        assertThat(steps.of(id).get(1).detail().get("reason").asString()).isEqualTo("not needed for this tenant");
    }

    @Test
    @DisplayName("a row left running by a crash is set back to pending, keeps its attempt, and runs again")
    void runningRowAtStartupIsRunAgain() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        f.runner.runDue(id);
        steps.begin(id, Process.PROVISION, "two", CLOCK.instant());
        assertThat(states(id)).containsExactly(StepState.DONE, StepState.RUNNING, StepState.PENDING);

        assertThat(steps.recoverRunning()).isGreaterThanOrEqualTo(1);
        assertThat(states(id)).containsExactly(StepState.DONE, StepState.PENDING, StepState.PENDING);
        assertThat(steps.of(id).get(1).attempt()).isEqualTo(1);
        f.runner.runDue(id);

        assertThat(states(id)).containsExactly(StepState.DONE, StepState.DONE, StepState.PENDING);
        assertThat(f.two.calls).containsExactly(id + "#2");
    }

    @Test
    @DisplayName("every tick recovers a running row, not only the first: each such step runs again once")
    void everyTickRecoversARunningRow() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        // Not through runDue: it recovers too, and this test is about the tick.
        steps.begin(id, Process.PROVISION, "one", CLOCK.instant());
        steps.finish(id, Process.PROVISION, "one", new StepResult.Done(null), CLOCK.instant());
        steps.begin(id, Process.PROVISION, "two", CLOCK.instant());

        f.runner.tick();

        // The tick runs every due tenant in the shared database, other tests' too: only this tenant's calls count.
        assertThat(states(id)).containsExactly(StepState.DONE, StepState.DONE, StepState.PENDING);
        assertThat(f.two.calls).filteredOn(call -> call.startsWith(id)).containsExactly(id + "#2");

        String other = f.newTenant();
        steps.begin(other, Process.PROVISION, "one", CLOCK.instant());
        f.runner.tick();

        assertThat(states(other).get(0)).isEqualTo(StepState.DONE);
        assertThat(f.one.calls).filteredOn(call -> call.startsWith(other)).containsExactly(other + "#2");
    }

    @Test
    @DisplayName("a step whose outcome could not be written (finish and fail both throw) runs again at the next pass")
    void stepWhoseOutcomeWasNotWrittenRunsAgain() {
        String id = slug();
        AtomicBoolean databaseAway = new AtomicBoolean();
        // The database goes away after the step ran: its outcome and the failure that follows both fail to be written.
        StepStore flaky = new StepStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(dataSource)), mapper) {
            @Override
            public void finish(String tenantId, Process process, String step, StepResult result, Instant now) {
                if (tenantId.equals(id) && databaseAway.get()) {
                    throw new DataAccessResourceFailureException("the database is away");
                }
                super.finish(tenantId, process, step, result, now);
            }

            @Override
            public void fail(String tenantId, Process process, String step, String error, Instant now) {
                if (tenantId.equals(id) && databaseAway.getAndSet(false)) {
                    throw new DataAccessResourceFailureException("the database is still away");
                }
                super.fail(tenantId, process, step, error, now);
            }
        };
        Scripted one = new Scripted("one");
        LifecycleRunner runner = new LifecycleRunner(flaky, tenants, List.of(one, new Scripted("two"), new Scripted("three")), CLOCK);
        tenants.insert(tenant(id));
        flaky.start(id, Process.PROVISION, NAMES);
        databaseAway.set(true);

        runner.tick();
        assertThat(states(id)).containsExactly(StepState.RUNNING, StepState.PENDING, StepState.PENDING);

        runner.tick();

        assertThat(states(id).get(0)).isEqualTo(StepState.DONE);
        assertThat(one.calls).filteredOn(call -> call.startsWith(id)).containsExactly(id + "#1", id + "#2");
    }

    @Test
    @DisplayName("one tenant failing does not stop another, in a tick that covers both")
    void oneTenantFailingDoesNotBlockAnother() {
        Fixture f = new Fixture();
        String bad = f.newTenant();
        String good = f.newTenant();
        f.one.behaviour.put(bad, r -> {
            throw new IllegalStateException("boom");
        });

        f.runner.tick();
        f.runner.tick();
        f.runner.tick();
        f.runner.tick();

        assertThat(states(bad)).containsExactly(StepState.FAILED, StepState.PENDING, StepState.PENDING);
        assertThat(states(good)).containsOnly(StepState.DONE);
        assertThat(f.one.calls.stream().filter(c -> c.startsWith(bad)).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("the recorded error never holds a password, a token or a URL's userinfo")
    void errorTextNeverHoldsASecret() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        f.one.behaviour.put(id, r -> {
            throw new StepFailedException("connect jdbc:postgresql://admin:hunter2@db/x failed, password=hunter3 token=hunter4");
        });

        f.runner.runDue(id);

        String error = steps.of(id).get(0).error();
        assertThat(error).contains("***").doesNotContain("hunter");
        assertThat(error).isEqualTo("StepFailedException: connect jdbc:postgresql://***@db/x failed, password=***");
    }

    @Test
    @DisplayName("runDue recovers a running row first, as a tick does")
    void runDueRecoversBeforeItRuns() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        steps.begin(id, Process.PROVISION, "one", CLOCK.instant());
        assertThat(states(id)).containsExactly(StepState.RUNNING, StepState.PENDING, StepState.PENDING);

        f.runner.runDue(id);

        assertThat(states(id)).containsExactly(StepState.DONE, StepState.PENDING, StepState.PENDING);
        assertThat(f.one.calls).containsExactly(id + "#2");
    }

    @Test
    @DisplayName("begin refuses a failed step: only a retry moves it back to pending")
    void beginRefusesAFailedStep() {
        Fixture f = new Fixture();
        String id = f.newTenant();
        steps.begin(id, Process.PROVISION, "one", CLOCK.instant());
        steps.fail(id, Process.PROVISION, "one", "boom", CLOCK.instant());

        assertThatThrownBy(() -> steps.begin(id, Process.PROVISION, "one", CLOCK.instant()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("failed");
        assertThat(states(id)).containsExactly(StepState.FAILED, StepState.PENDING, StepState.PENDING);
    }

    @Test
    @DisplayName("a tick and an API-triggered runDue never run together: the second waits for the first")
    void tickAndRunDueAreSerialised() throws Exception {
        Fixture f = new Fixture();
        String id = f.newTenant();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.one.behaviour.put(id, r -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new StepResult.Done(null);
        });

        Thread ticker = new Thread(f.runner::tick);
        ticker.start();
        assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
        Thread api = new Thread(() -> f.runner.runDue(id));
        api.start();
        await().atMost(Duration.ofSeconds(30)).until(() -> api.getState() == Thread.State.WAITING);
        // The tick also advanced tenants other tests left open; only this tenant's calls tell.
        assertThat(f.two.calls).noneMatch(call -> call.startsWith(id));

        release.countDown();
        ticker.join(30_000);
        api.join(30_000);

        assertThat(api.isAlive()).isFalse();
        assertThat(f.one.calls).filteredOn(call -> call.startsWith(id)).containsExactly(id + "#1");
        assertThat(f.two.calls).filteredOn(call -> call.startsWith(id)).containsExactly(id + "#1");
    }

    /** A clock the test moves. */
    private static final class MovableClock extends Clock {
        private volatile Instant now = Instant.now();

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
}
