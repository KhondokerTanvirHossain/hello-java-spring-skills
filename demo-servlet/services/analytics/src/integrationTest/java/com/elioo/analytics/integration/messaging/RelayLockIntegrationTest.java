package com.elioo.analytics.integration.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import com.elioo.analytics.core.messaging.RelayLock;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

/**
 * {@link RelayLock} on the servlet stack against real Postgres (P50, spec §5.3): one instance
 * holds the relay's advisory lock at a time, on its own connection outside the pool, and a lock
 * connection the server ends loses the leadership on its owner's next round (Review Focus 2). The
 * reactive stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("RelayLock on the servlet stack")
class RelayLockIntegrationTest extends AbstractMessagingIntegrationTest {

    /** Not the service's own lock id, so a running relay never competes with these tests. */
    private static final long LOCK_ID = 5_005_050L;
    private static final String NAME_A = "analytics-outbox-relay-lock-a";
    private static final String NAME_B = "analytics-outbox-relay-lock-b";
    private static final Duration WAIT = Duration.ofSeconds(10);

    @Autowired
    private DataSource dataSource;

    @Value("${spring.datasource.url}")
    private String url;

    @Value("${spring.datasource.username}")
    private String username;

    @Value("${spring.datasource.password}")
    private String password;

    private DataSource unpooled;
    private RelayLock lockA;
    private RelayLock lockB;

    @BeforeEach
    void locks() throws SQLException {
        // As the kit wires it: a driver connection from the service's own settings, never Hikari's.
        unpooled = new SimpleDriverDataSource(DriverManager.getDriver(url), url, username, password);
        lockA = new RelayLock(unpooled, LOCK_ID, NAME_A);
        lockB = new RelayLock(unpooled, LOCK_ID, NAME_B);
    }

    @AfterEach
    void releaseBoth() {
        lockA.release();
        lockB.release();
    }

    /** The pid of the session holding the lock, or null when none does. */
    private Integer holderPid() {
        return jdbcClient.sql("""
                        SELECT pid FROM pg_locks
                        WHERE locktype = 'advisory' AND granted AND objsubid = 1
                          AND ((classid::bigint << 32) | objid::bigint) = :id
                        """)
                .param("id", LOCK_ID)
                .query(Integer.class)
                .optional().orElse(null);
    }

    private String applicationNameOf(int pid) {
        return jdbcClient.sql("SELECT application_name FROM pg_stat_activity WHERE pid = :pid")
                .param("pid", pid)
                .query(String.class)
                .single();
    }

    /**
     * Ends the lock holder's session from a session of the container's superuser, as a DBA or a failover would: the
     * app's own login may end only its own role's sessions, and with tenancy the app login is not the lock's.
     */
    private void terminateHolder() throws SQLException {
        Integer pid = holderPid();
        assertThat(pid).as("a session holds the lock").isNotNull();
        // With a timeout, pg_terminate_backend waits until the session has ended and its locks are gone.
        try (Connection dba = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                Statement statement = dba.createStatement();
                ResultSet terminated = statement.executeQuery("SELECT pg_terminate_backend(" + pid + ", 5000)")) {
            assertThat(terminated.next()).isTrue();
            assertThat(terminated.getBoolean(1)).isTrue();
        }
        assertThat(holderPid()).isNull();
    }

    /** Hikari's connections in use: a connection the lock borrowed would never come back. */
    private int poolConnectionsInUse() throws SQLException {
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        return pool.getActiveConnections();
    }

    /** The sessions named {@code name} in pg_stat_activity. */
    private long sessionsNamed(String name) {
        return jdbcClient.sql("SELECT count(*) FROM pg_stat_activity WHERE application_name = :name")
                .param("name", name)
                .query(Long.class)
                .single();
    }

    @Test
    @DisplayName("of two instances on one lock id, the first holds it and the second does not")
    void onlyOneHolds() {
        assertThat(lockA.holdOrTry()).isTrue();
        assertThat(lockB.holdOrTry()).isFalse();

        assertThat(lockA.held()).isTrue();
        assertThat(lockB.held()).isFalse();
        // The holder keeps it round after round; the other keeps asking.
        assertThat(lockA.holdOrTry()).isTrue();
        assertThat(lockB.holdOrTry()).isFalse();
    }

    @Test
    @DisplayName("once the holder releases the lock, the other instance's next try takes it")
    void releaseLetsTheOtherTakeOver() {
        assertThat(lockA.holdOrTry()).isTrue();
        assertThat(lockB.holdOrTry()).isFalse();

        lockA.release();

        assertThat(lockA.held()).isFalse();
        assertThat(lockB.holdOrTry()).isTrue();
        assertThat(lockB.held()).isTrue();
        assertThat(lockA.holdOrTry()).isFalse();
    }

    @Test
    @DisplayName("a closed leader connection frees the lock: the other takes it, and the old leader learns it lost")
    void closedLeaderConnectionFreesTheLock() throws SQLException {
        AtomicReference<Connection> opened = new AtomicReference<>();
        DataSource capturing = new DelegatingDataSource(unpooled) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                opened.set(connection);
                return connection;
            }
        };
        lockA = new RelayLock(capturing, LOCK_ID, NAME_A);
        assertThat(lockA.holdOrTry()).isTrue();

        opened.get().close();
        // The server ends the session once it reads the close; its lock goes with it.
        await().atMost(WAIT).until(() -> holderPid() == null);

        assertThat(lockB.holdOrTry()).isTrue();
        assertThat(lockA.holdOrTry()).isFalse();
        assertThat(lockA.held()).isFalse();
        assertThat(lockB.held()).isTrue();
    }

    @Test
    @DisplayName("the lock session has the server end it within 45 s of its leader going silent: TCP keepalives and a user timeout")
    void lockSessionEndsWithinASilentLeadersMinute() throws SQLException {
        AtomicReference<Connection> opened = new AtomicReference<>();
        DataSource capturing = new DelegatingDataSource(unpooled) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                opened.set(connection);
                return connection;
            }
        };
        lockA = new RelayLock(capturing, LOCK_ID, NAME_A);
        assertThat(lockA.holdOrTry()).isTrue();

        // SHOW answers what the server's socket has: a leader whose host vanished (a half-open
        // connection) is found after 30 s idle and 3 probes 5 s apart, or 45 s of unacknowledged
        // data, not after the kernel's two hours; its lock goes with the session.
        Map<String, String> settings = new LinkedHashMap<>();
        try (Statement statement = opened.get().createStatement()) {
            for (String name : List.of("tcp_keepalives_idle", "tcp_keepalives_interval", "tcp_keepalives_count",
                    "tcp_user_timeout")) {
                try (ResultSet result = statement.executeQuery("SHOW " + name)) {
                    result.next();
                    settings.put(name, result.getString(1));
                }
            }
        }
        assertThat(settings).containsExactly(entry("tcp_keepalives_idle", "30"), entry("tcp_keepalives_interval", "5"),
                entry("tcp_keepalives_count", "3"), entry("tcp_user_timeout", "45000"));
    }

    @Test
    @DisplayName("a lock connection the server ends loses the leadership: never two holders, over 20 alternating calls")
    void terminatedLockConnectionLosesLeadership() throws SQLException {
        assertThat(lockA.holdOrTry()).isTrue();
        assertThat(lockB.holdOrTry()).isFalse();

        // Ten rounds of two calls each. Every round the leader's session is ended first; the round's
        // first caller alternates between the old leader (it reacquires: nobody else is trying) and
        // the follower (it takes over, and the old leader's next call answers false).
        for (int round = 0; round < 10; round++) {
            RelayLock leader = lockA.held() ? lockA : lockB;
            RelayLock follower = leader == lockA ? lockB : lockA;
            terminateHolder();

            if (round % 2 == 0) {
                assertThat(leader.holdOrTry()).as("round %d: the old leader reacquires", round).isTrue();
                assertThat(follower.holdOrTry()).as("round %d: the follower stays out", round).isFalse();
            } else {
                assertThat(follower.holdOrTry()).as("round %d: the follower takes over", round).isTrue();
                assertThat(leader.holdOrTry()).as("round %d: the old leader learns it lost", round).isFalse();
            }

            assertThat(lockA.held() && lockB.held()).as("round %d: two holders", round).isFalse();
            assertThat(lockA.held() || lockB.held()).as("round %d: no holder", round).isTrue();
        }
    }

    @Test
    @DisplayName("the lock's connection is its own session, named apart from the pool's, and takes nothing from the pool")
    void lockIsNotAPoolConnection() throws SQLException {
        String poolName = jdbcClient.sql("SELECT current_setting('application_name')").query(String.class).single();
        int before = poolConnectionsInUse();

        assertThat(lockA.holdOrTry()).isTrue();

        assertThat(poolConnectionsInUse()).as("Hikari's active connections while the lock is held").isEqualTo(before);
        Integer pid = holderPid();
        assertThat(pid).isNotNull();
        assertThat(applicationNameOf(pid)).isEqualTo(NAME_A).isNotEqualTo(poolName);
        List<Integer> poolPids = jdbcClient.sql("SELECT pid FROM pg_stat_activity WHERE application_name = :name")
                .param("name", poolName)
                .query(Integer.class)
                .list();
        assertThat(poolPids).isNotEmpty().doesNotContain(pid);
    }

    @Test
    @DisplayName("overlapping calls run one at a time: one session, and no lock left behind after release")
    void overlappingCallsLeaveOneSessionAndNoLeakedLock() throws Exception {
        try (ExecutorService threads = Executors.newFixedThreadPool(10)) {
            List<Future<Boolean>> answers = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                answers.add(threads.submit(lockA::holdOrTry));
            }
            for (Future<Boolean> answer : answers) {
                assertThat(answer.get(30, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(lockA.held()).isTrue();
            assertThat(sessionsNamed(NAME_A)).as("lock sessions").isEqualTo(1);
            assertThat(applicationNameOf(holderPid())).isEqualTo(NAME_A);

            // A stop overlapping a round: whichever runs last decides, and nothing is left unreferenced.
            List<Future<?>> overlapping = List.of(threads.submit(lockA::holdOrTry),
                    threads.submit(lockA::release), threads.submit(lockA::holdOrTry));
            for (Future<?> call : overlapping) {
                call.get(30, TimeUnit.SECONDS);
            }
        }
        lockA.release();

        assertThat(lockA.held()).isFalse();
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(sessionsNamed(NAME_A)).as("lock sessions after release").isZero();
            assertThat(holderPid()).as("lock holder after release").isNull();
        });
    }
}
