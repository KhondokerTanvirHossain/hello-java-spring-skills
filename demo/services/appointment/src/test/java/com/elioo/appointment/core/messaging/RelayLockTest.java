package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import io.r2dbc.spi.ConnectionFactories;
import reactor.core.publisher.Mono;

/**
 * The relay lock's open is bounded (P50): a database that takes the TCP connection and never answers the login (a
 * server that hangs, a proxy whose backend is gone) leaves this instance not leading within seconds, and a release
 * queued behind that open (the relay stopping) ends too. The server is a socket on 127.0.0.1 that listens and never
 * accepts: the kernel completes the handshake, nothing ever answers. The real driver connects to it.
 */
@DisplayName("RelayLock")
class RelayLockTest {

    @Test
    @DisplayName("a database that never answers the login is not led, in seconds, and a release behind it ends too")
    void silentDatabaseIsNotLed() throws IOException {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            RelayLock lock = new RelayLock(ConnectionFactories.get("r2dbc:postgresql://app:secret@127.0.0.1:"
                    + silent.getLocalPort() + "/service"), 42L, "appointment-outbox-relay-lock");

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                Mono<Boolean> round = lock.holdOrTry().cache();
                round.onErrorComplete().subscribe();
                // The relay stops while the round still waits for the database: the release waits for it, then ends.
                lock.release().block(Duration.ofSeconds(5));
                assertThatThrownBy(() -> round.block(Duration.ofSeconds(5)))
                        .isInstanceOf(DataAccessResourceFailureException.class)
                        .hasCauseInstanceOf(TimeoutException.class);
            });
            assertThat(lock.held()).isFalse();
        }
    }
}
