package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.integration.security.TestJwts;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Mono;

/**
 * A failure to get a database connection or to start a transaction answers 500 DATABASE_ERROR
 * (GUIDE §8, accepted: P38), whichever layer met it first, and within the pool's wait. The pool is
 * shrunk to one connection and it is held.
 */
@DisplayName("Database unavailable")
@Import({DatabaseUnavailableIntegrationTest.Probe.class, DatabaseUnavailableIntegrationTest.ProbeService.class})
// With tenancy the pool a connection with no tenant comes from is the platform database's (P51).
@TestPropertySource(properties = {
    "spring.r2dbc.pool.max-size=1",
    "elioo.tenancy.databases.shared-1.max-pool-size=1",
    "spring.r2dbc.pool.initial-size=1",
    "spring.r2dbc.pool.max-acquire-time=1s"
})
@DirtiesContext
class DatabaseUnavailableIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/test/kit-a";

    /** The service whose transaction cannot start. */
    @TestComponent
    static class ProbeService {

        @Transactional
        Mono<String> probe() {
            return Mono.just("probed");
        }
    }

    /** Test-only routes: one that starts a transaction, one that reads with none. */
    @TestComponent
    @RestController
    static class Probe {

        private final ProbeService service;
        private final DatabaseClient client;

        Probe(ProbeService service, DatabaseClient client) {
            this.service = service;
            this.client = client;
        }

        @GetMapping(BASE + "/db-probe")
        Mono<String> probe() {
            return service.probe();
        }

        @GetMapping(BASE + "/db-read")
        Mono<Integer> read() {
            return client.sql("select 1 as one").map(row -> row.get("one", Integer.class)).one();
        }
    }

    @Autowired
    private ConnectionFactory connectionFactory;

    private Connection held;

    /** Takes the one connection the pool has. */
    private void holdEveryConnection() {
        held = Mono.from(connectionFactory.create()).block();
    }

    @AfterEach
    void releaseConnection() {
        if (held != null) {
            Mono.from(held.close()).block();
            held = null;
        }
    }

    /**
     * Both routes answer 200 while the pool is free. This also warms the first request's one-time
     * costs, so the timing below measures the pool's wait and not a cold start.
     */
    @BeforeEach
    void routesAnswerWhileThePoolIsFree() {
        for (String path : List.of(BASE + "/db-probe", BASE + "/db-read")) {
            webTestClient.get().uri(path)
                    .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                    .exchange()
                    .expectStatus().isOk();
        }
    }

    private void expectDatabaseError(String path) {
        long started = System.nanoTime();
        webTestClient.get().uri(path)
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
    void transactionStartWithNoFreeConnectionIsDatabaseError() {
        holdEveryConnection();

        expectDatabaseError(BASE + "/db-probe");
    }

    @Test
    @DisplayName("a read that cannot get a connection is 500 DATABASE_ERROR within the pool's wait")
    void readWithNoFreeConnectionIsDatabaseError() {
        holdEveryConnection();

        expectDatabaseError(BASE + "/db-read");
    }
}
