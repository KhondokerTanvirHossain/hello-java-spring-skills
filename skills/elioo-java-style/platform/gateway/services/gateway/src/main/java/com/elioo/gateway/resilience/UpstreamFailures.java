package com.elioo.gateway.resilience;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import io.netty.channel.ConnectTimeoutException;

/**
 * What counts as an upstream failure, read from the whole cause chain. A 504 raised by the gateway
 * for a slow service carries the timeout as its cause, so the chain alone decides. Three timeout types
 * count: Spring Cloud Gateway's own {@code support.TimeoutException} (the route's response timeout,
 * always behind a 504 {@code ResponseStatusException}), the JDK's (the time limiter) and Netty's.
 */
public final class UpstreamFailures {

    private static final int MAX_DEPTH = 16;

    private UpstreamFailures() {
    }

    /** No connection was made: refused, timed out connecting, or the host is unknown. */
    public static boolean isConnectFailure(Throwable t) {
        return inChain(t, c -> c instanceof ConnectException || c instanceof ConnectTimeoutException
                || c instanceof UnknownHostException);
    }

    /** The service did not answer in time: a timeout, the gateway's, the JDK's or Netty's, anywhere in the chain. */
    public static boolean isUpstreamTimeout(Throwable t) {
        return inChain(t, c -> c instanceof org.springframework.cloud.gateway.support.TimeoutException
                || c instanceof TimeoutException || c instanceof io.netty.handler.timeout.TimeoutException);
    }

    /** A failure for the breaker. */
    public static boolean isRecorded(Throwable t) {
        return isConnectFailure(t) || isUpstreamTimeout(t);
    }

    private static boolean inChain(Throwable t, Predicate<Throwable> match) {
        Throwable c = t;
        for (int depth = 0; c != null && depth < MAX_DEPTH; depth++) {
            if (match.test(c)) {
                return true;
            }
            c = c.getCause();
        }
        return false;
    }
}
