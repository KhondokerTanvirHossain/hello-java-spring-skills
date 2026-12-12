package com.elioo.gateway.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;

class UpstreamFailuresTest {

    @Test
    void connectFailuresAreFoundAnywhereInTheCauseChain() {
        assertThat(UpstreamFailures.isConnectFailure(new ConnectException("refused"))).isTrue();
        assertThat(UpstreamFailures.isConnectFailure(new ConnectTimeoutException("slow"))).isTrue();
        assertThat(UpstreamFailures.isConnectFailure(new UnknownHostException("nowhere"))).isTrue();
        assertThat(UpstreamFailures.isConnectFailure(new IllegalStateException("x", new IOException("y", new ConnectException())))).isTrue();
    }

    @Test
    void aResetOrAClosedConnectionIsNotAConnectFailure() {
        assertThat(UpstreamFailures.isConnectFailure(new IOException("Connection reset by peer"))).isFalse();
        assertThat(UpstreamFailures.isConnectFailure(new TimeoutException())).isFalse();
        assertThat(UpstreamFailures.isConnectFailure(null)).isFalse();
    }

    /** The shape NettyRoutingFilter raises for a route's response timeout: a 504 caused by the gateway's own type. */
    @Test
    void timeoutsAreFoundIncludingTheOnesBehindA504() {
        assertThat(UpstreamFailures.isUpstreamTimeout(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "late",
                new org.springframework.cloud.gateway.support.TimeoutException("late")))).isTrue();
        assertThat(UpstreamFailures.isUpstreamTimeout(new TimeoutException("late"))).isTrue();
        assertThat(UpstreamFailures.isUpstreamTimeout(ReadTimeoutException.INSTANCE)).isTrue();
        assertThat(UpstreamFailures.isUpstreamTimeout(new ConnectException())).isFalse();
        assertThat(UpstreamFailures.isUpstreamTimeout(new ResponseStatusException(HttpStatus.BAD_REQUEST))).isFalse();
    }

    @Test
    void recordedIsEitherKindAndNothingElse() {
        assertThat(UpstreamFailures.isRecorded(new ConnectException())).isTrue();
        assertThat(UpstreamFailures.isRecorded(new TimeoutException())).isTrue();
        assertThat(UpstreamFailures.isRecorded(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "late",
                new org.springframework.cloud.gateway.support.TimeoutException("late")))).isTrue();
        assertThat(UpstreamFailures.isRecorded(new IllegalArgumentException("bug"))).isFalse();
    }

    @Test
    void aCyclicCauseChainEnds() {
        Exception a = new Exception("a");
        Exception b = new Exception("b", a);
        a.initCause(b);
        assertThat(UpstreamFailures.isRecorded(a)).isFalse();
    }
}
