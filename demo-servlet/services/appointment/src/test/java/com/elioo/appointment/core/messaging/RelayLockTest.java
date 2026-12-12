package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

/**
 * The relay lock's open is bounded (P50): a database that takes the TCP connection and never answers the login (a
 * server that hangs, a proxy whose backend is gone) leaves this instance not leading within seconds, and a release
 * queued behind that open (the relay stopping) ends too. The server is a socket on 127.0.0.1 that listens and never
 * accepts: the kernel completes the handshake, nothing ever answers. The real driver, with its own settings left as a
 * service has them (no socket or login timeout), connects to it.
 */
@DisplayName("RelayLock")
class RelayLockTest {

    @Test
    @DisplayName("a database that never answers the login is not led, in seconds, and a release behind it ends too")
    void silentDatabaseIsNotLed() throws IOException, SQLException {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + silent.getLocalPort() + "/service";
            RelayLock lock = new RelayLock(new SimpleDriverDataSource(DriverManager.getDriver(url), url, "app", "secret"),
                    42L, "appointment-outbox-relay-lock");

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                CompletableFuture<Void> round = CompletableFuture.runAsync(() -> assertThatThrownBy(lock::holdOrTry)
                        .isInstanceOf(DataAccessResourceFailureException.class)
                        .hasCauseInstanceOf(SQLTimeoutException.class));
                Thread.sleep(200);
                // The relay stops while the round still waits for the database: the release waits for it, then ends.
                lock.release();
                round.get(5, TimeUnit.SECONDS);
            });
            assertThat(lock.held()).isFalse();
        }
    }
}
