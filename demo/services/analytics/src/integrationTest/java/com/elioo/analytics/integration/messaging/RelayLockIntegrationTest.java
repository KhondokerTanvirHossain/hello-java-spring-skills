package com.elioo.analytics.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;

import com.elioo.analytics.core.messaging.RelayLock;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.pool.PoolMetrics;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.ValidationDepth;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * {@link RelayLock} on the reactive stack against real Postgres (P50, spec §5.3): one instance
 * holds the relay's advisory lock at a time, on its own connection outside the pool, and a lock
 * connection the server ends loses the leadership on its owner's next round (Review Focus 2). With
 * tenancy (P51) the service's factory routes over a pool per database, and the kit gives each
 * database's lock that pool's own factory: here a pool of the test's own, on the same database,
 * stands in for it. The servlet stack's test of the same name asks the same questions and expects
 * the same answers.
 */
@DisplayName("RelayLock on the reactive stack")
class RelayLockIntegrationTest extends AbstractMessagingIntegrationTest {

    /** Not the service's own lock id, so a running relay never competes with these tests. */
    private static final long LOCK_ID = 5_005_050L;
    private static final String NAME_A = "analytics-outbox-relay-lock-a";
    private static final String NAME_B = "analytics-outbox-relay-lock-b";
    private static final Duration WAIT = Duration.ofSeconds(10);

    @Autowired
    private ConnectionFactory connectionFactory;

    private ConnectionPool pool;
    /** A pool this test made (with tenancy), disposed after each test; null when the pool is the service's. */
    private ConnectionPool ownPool;
    private ConnectionFactory unpooled;
    private RelayLock lockA;
    private RelayLock lockB;

    @BeforeEach
    void locks() {
        if (connectionFactory instanceof ConnectionPool servicePool) {
            pool = servicePool;
        } else {
            ownPool = new ConnectionPool(ConnectionPoolConfiguration.builder(unpooled(connectionFactory)).maxSize(2)
                    .build());
            pool = ownPool;
        }
        unpooled = pool.unwrap();
        lockA = new RelayLock(unpooled, LOCK_ID, NAME_A);
        lockB = new RelayLock(unpooled, LOCK_ID, NAME_B);
    }

    @AfterEach
    void releaseBoth() {
        lockA.release().block();
        lockB.release().block();
        if (ownPool != null) {
            ownPool.dispose();
        }
    }

    /** The pid of the session holding the lock, or null when none does. */
    private Integer holderPid() {
        return testData.sql("""
                        SELECT pid FROM pg_locks
                        WHERE locktype = 'advisory' AND granted AND objsubid = 1
                          AND ((classid::bigint << 32) | objid::bigint) = :id
                        """)
                .bind("id", LOCK_ID)
                .map(row -> row.get("pid", Integer.class))
                .one().block();
    }

    private String applicationNameOf(int pid) {
        return testData.sql("SELECT application_name FROM pg_stat_activity WHERE pid = :pid")
                .bind("pid", pid)
                .map(row -> row.get("application_name", String.class))
                .one().block();
    }

    /**
     * Ends the lock holder's session from the tests' own session, the container's superuser, as a DBA or a failover
     * would: with tenancy the app login is not the lock's, and may end only its own role's sessions.
     */
    private void terminateHolder() {
        Integer pid = holderPid();
        assertThat(pid).as("a session holds the lock").isNotNull();
        // With a timeout, pg_terminate_backend waits until the session has ended and its locks are gone.
        Boolean terminated = testData.sql("SELECT pg_terminate_backend(:pid, 5000) AS done")
                .bind("pid", pid)
                .map(row -> row.get("done", Boolean.class))
                .one().block();
        assertThat(terminated).isTrue();
        assertThat(holderPid()).isNull();
    }

    /** The pool's connections in use: a connection the lock borrowed would never come back. */
    private long poolConnectionsInUse() {
        PoolMetrics metrics = pool.getMetrics().orElseThrow();
        return metrics.acquiredSize();
    }

    /** The sessions named {@code name} in pg_stat_activity. */
    private long sessionsNamed(String name) {
        return testData.sql("SELECT count(*) AS n FROM pg_stat_activity WHERE application_name = :name")
                .bind("name", name)
                .map(row -> row.get("n", Long.class))
                .one().block();
    }

    @Test
    @DisplayName("of two instances on one lock id, the first holds it and the second does not")
    void onlyOneHolds() {
        assertThat(lockA.holdOrTry().block()).isTrue();
        assertThat(lockB.holdOrTry().block()).isFalse();

        assertThat(lockA.held()).isTrue();
        assertThat(lockB.held()).isFalse();
        // The holder keeps it round after round; the other keeps asking.
        assertThat(lockA.holdOrTry().block()).isTrue();
        assertThat(lockB.holdOrTry().block()).isFalse();
    }

    @Test
    @DisplayName("once the holder releases the lock, the other instance's next try takes it")
    void releaseLetsTheOtherTakeOver() {
        assertThat(lockA.holdOrTry().block()).isTrue();
        assertThat(lockB.holdOrTry().block()).isFalse();

        lockA.release().block();

        assertThat(lockA.held()).isFalse();
        assertThat(lockB.holdOrTry().block()).isTrue();
        assertThat(lockB.held()).isTrue();
        assertThat(lockA.holdOrTry().block()).isFalse();
    }

    @Test
    @DisplayName("a closed leader connection frees the lock: the other takes it, and the old leader learns it lost")
    void closedLeaderConnectionFreesTheLock() {
        AtomicReference<Connection> opened = new AtomicReference<>();
        ConnectionFactory capturing = new ConnectionFactory() {
            @Override
            public Publisher<? extends Connection> create() {
                return Mono.from(unpooled.create()).doOnNext(opened::set);
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return unpooled.getMetadata();
            }
        };
        lockA = new RelayLock(capturing, LOCK_ID, NAME_A);
        assertThat(lockA.holdOrTry().block()).isTrue();

        Mono.from(opened.get().close()).block();
        // The server ends the session once it reads the close; its lock goes with it.
        await().atMost(WAIT).until(() -> holderPid() == null);

        assertThat(lockB.holdOrTry().block()).isTrue();
        assertThat(lockA.holdOrTry().block()).isFalse();
        assertThat(lockA.held()).isFalse();
        assertThat(lockB.held()).isTrue();
    }

    @Test
    @DisplayName("the lock session has the server end it within 45 s of its leader going silent: TCP keepalives and a user timeout")
    void lockSessionEndsWithinASilentLeadersMinute() {
        AtomicReference<Connection> opened = new AtomicReference<>();
        ConnectionFactory capturing = new ConnectionFactory() {
            @Override
            public Publisher<? extends Connection> create() {
                return Mono.from(unpooled.create()).doOnNext(opened::set);
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return unpooled.getMetadata();
            }
        };
        lockA = new RelayLock(capturing, LOCK_ID, NAME_A);
        assertThat(lockA.holdOrTry().block()).isTrue();

        // SHOW answers what the server's socket has: a leader whose host vanished (a half-open
        // connection) is found after 30 s idle and 3 probes 5 s apart, or 45 s of unacknowledged
        // data, not after the kernel's two hours; its lock goes with the session.
        Map<String, String> settings = new LinkedHashMap<>();
        for (String name : List.of("tcp_keepalives_idle", "tcp_keepalives_interval", "tcp_keepalives_count",
                "tcp_user_timeout")) {
            settings.put(name, Mono.from(opened.get().createStatement("SHOW " + name).execute())
                    .flatMap(result -> Mono.from(result.map((row, metadata) -> row.get(0, String.class))))
                    .block());
        }
        assertThat(settings).containsExactly(entry("tcp_keepalives_idle", "30"), entry("tcp_keepalives_interval", "5"),
                entry("tcp_keepalives_count", "3"), entry("tcp_user_timeout", "45000"));
    }

    @Test
    @DisplayName("a lock connection the server ends loses the leadership: never two holders, over 20 alternating calls")
    void terminatedLockConnectionLosesLeadership() {
        assertThat(lockA.holdOrTry().block()).isTrue();
        assertThat(lockB.holdOrTry().block()).isFalse();

        // Ten rounds of two calls each. Every round the leader's session is ended first; the round's
        // first caller alternates between the old leader (it reacquires: nobody else is trying) and
        // the follower (it takes over, and the old leader's next call answers false).
        for (int round = 0; round < 10; round++) {
            RelayLock leader = lockA.held() ? lockA : lockB;
            RelayLock follower = leader == lockA ? lockB : lockA;
            terminateHolder();

            if (round % 2 == 0) {
                assertThat(leader.holdOrTry().block()).as("round %d: the old leader reacquires", round).isTrue();
                assertThat(follower.holdOrTry().block()).as("round %d: the follower stays out", round).isFalse();
            } else {
                assertThat(follower.holdOrTry().block()).as("round %d: the follower takes over", round).isTrue();
                assertThat(leader.holdOrTry().block()).as("round %d: the old leader learns it lost", round).isFalse();
            }

            assertThat(lockA.held() && lockB.held()).as("round %d: two holders", round).isFalse();
            assertThat(lockA.held() || lockB.held()).as("round %d: no holder", round).isTrue();
        }
    }

    @Test
    @DisplayName("the lock's connection is its own session, named apart from the pool's, and takes nothing from the pool")
    void lockIsNotAPoolConnection() {
        String poolName = databaseClient.sql("SELECT current_setting('application_name') AS name")
                .map(row -> row.get("name", String.class))
                .one().block();
        long before = poolConnectionsInUse();

        assertThat(lockA.holdOrTry().block()).isTrue();

        assertThat(poolConnectionsInUse()).as("pool connections in use while the lock is held").isEqualTo(before);
        Integer pid = holderPid();
        assertThat(pid).isNotNull();
        assertThat(applicationNameOf(pid)).isEqualTo(NAME_A).isNotEqualTo(poolName);
        List<Integer> poolPids = testData.sql("SELECT pid FROM pg_stat_activity WHERE application_name = :name")
                .bind("name", poolName)
                .map(row -> row.get("pid", Integer.class))
                .all().collectList().block();
        assertThat(poolPids).isNotEmpty().doesNotContain(pid);
    }

    @Test
    @DisplayName("overlapping calls run one at a time: one session, and no lock left behind after release")
    void overlappingCallsLeaveOneSessionAndNoLeakedLock() {
        List<Boolean> answers = Flux.range(0, 10)
                .flatMap(i -> lockA.holdOrTry().subscribeOn(Schedulers.parallel()))
                .collectList().block();

        assertThat(answers).hasSize(10).containsOnly(true);
        assertThat(lockA.held()).isTrue();
        assertThat(sessionsNamed(NAME_A)).as("lock sessions").isEqualTo(1);
        assertThat(applicationNameOf(holderPid())).isEqualTo(NAME_A);

        // A stop overlapping a round: whichever runs last decides, and nothing is left unreferenced.
        Mono.when(lockA.holdOrTry().subscribeOn(Schedulers.parallel()),
                lockA.release().subscribeOn(Schedulers.parallel()),
                lockA.holdOrTry().subscribeOn(Schedulers.parallel())).block();
        lockA.release().block();

        assertThat(lockA.held()).isFalse();
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(sessionsNamed(NAME_A)).as("lock sessions after release").isZero();
            assertThat(holderPid()).as("lock holder after release").isNull();
        });
    }

    @Test
    @DisplayName("a connect that hangs ends the call in time, not leading, and the connection that arrives late is closed")
    void slowConnectIsBoundedAndTheLateConnectionIsClosed() {
        AtomicReference<Connection> late = new AtomicReference<>();
        ConnectionFactory slow = new ConnectionFactory() {
            @Override
            public Publisher<? extends Connection> create() {
                return Mono.delay(Duration.ofSeconds(3))
                        .then(Mono.<Connection>from(unpooled.create()))
                        .doOnNext(late::set);
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return unpooled.getMetadata();
            }
        };
        lockA = new RelayLock(slow, LOCK_ID, NAME_A);
        long start = System.nanoTime();

        assertThatThrownBy(() -> lockA.holdOrTry().block()).isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertThat(lockA.held()).isFalse();
        // The calls queued behind it are not held up: the release runs at once.
        lockA.release().block(Duration.ofSeconds(1));
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(late.get()).as("the late connection arrived").isNotNull();
            assertThat(Mono.from(late.get().validate(ValidationDepth.LOCAL)).block()).as("still open").isFalse();
        });
        assertThat(holderPid()).isNull();
    }
}
