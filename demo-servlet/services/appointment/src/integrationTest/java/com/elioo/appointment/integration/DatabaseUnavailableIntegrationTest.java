package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.integration.security.TestJwts;

/**
 * A failure to get a database connection or to start a transaction answers 500 DATABASE_ERROR
 * (GUIDE §8, accepted: P38), whichever layer met it first, and within the pool's wait, never the
 * default 30 s. The pool is shrunk to two connections and both are held.
 */
@DisplayName("Database unavailable")
@Import({DatabaseUnavailableIntegrationTest.Probe.class, DatabaseUnavailableIntegrationTest.ProbeService.class})
// With tenancy the pool a connection with no tenant comes from is the platform database's (P51).
@TestPropertySource(properties = {
    "spring.datasource.hikari.maximum-pool-size=2",
    "elioo.tenancy.databases.shared-1.max-pool-size=2",
    "spring.datasource.hikari.connection-timeout=1000"
})
@DirtiesContext
class DatabaseUnavailableIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/test/kit-a";

    /** The service whose transaction cannot start. */
    @TestComponent
    static class ProbeService {

        @Transactional
        String probe() {
            return "probed";
        }
    }

    /** Test-only routes: one that starts a transaction, one that reads with none. */
    @TestComponent
    @RestController
    static class Probe {

        private final ProbeService service;
        private final JdbcClient jdbc;

        Probe(ProbeService service, JdbcClient jdbc) {
            this.service = service;
            this.jdbc = jdbc;
        }

        @GetMapping(BASE + "/db-probe")
        String probe() {
            return service.probe();
        }

        @GetMapping(BASE + "/db-read")
        Integer read() {
            return jdbc.sql("select 1").query(Integer.class).single();
        }
    }

    @Autowired
    private DataSource dataSource;

    private final List<Connection> held = new ArrayList<>();

    /** Takes every connection the pool has. */
    private void holdEveryConnection() throws SQLException {
        held.add(dataSource.getConnection());
        held.add(dataSource.getConnection());
    }

    @AfterEach
    void releaseConnections() throws SQLException {
        for (Connection connection : held) {
            connection.close();
        }
        held.clear();
    }

    /**
     * Both routes answer 200 while the pool is free. This also warms the first request's one-time
     * costs, so the timing below measures the pool's wait and not a cold start.
     */
    @BeforeEach
    void routesAnswerWhileThePoolIsFree() {
        for (String path : List.of(BASE + "/db-probe", BASE + "/db-read")) {
            restTestClient.get().uri(path)
                    .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                    .exchange()
                    .expectStatus().isOk();
        }
    }

    private void expectDatabaseError(String path) {
        long started = System.nanoTime();
        restTestClient.get().uri(path)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isEqualTo(500)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("DATABASE_ERROR");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("answered within the pool's wait")
                .isLessThan(Duration.ofMillis(2500));
    }

    @Test
    @DisplayName("a transaction that cannot get a connection is 500 DATABASE_ERROR within the pool's wait")
    void transactionStartWithNoFreeConnectionIsDatabaseError() throws Exception {
        holdEveryConnection();

        expectDatabaseError(BASE + "/db-probe");
    }

    @Test
    @DisplayName("a read that cannot get a connection is 500 DATABASE_ERROR within the pool's wait")
    void readWithNoFreeConnectionIsDatabaseError() throws Exception {
        holdEveryConnection();

        expectDatabaseError(BASE + "/db-read");
    }
}
