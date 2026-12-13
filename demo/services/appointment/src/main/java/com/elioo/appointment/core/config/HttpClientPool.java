package com.elioo.appointment.core.config;

import java.time.Duration;

import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * The outbound HTTP pool both stacks share (GUIDE §9 pool rule): its name, its idle and life times,
 * and the two builders. Reactor Netty is no stack type: both stacks' HTTP clients sit on it. Each
 * stack's {@code HttpClientConfig} wires the result into its own client.
 */
public final class HttpClientPool {

    /** The pool's name, as Reactor Netty's logs and metrics show it. */
    public static final String POOL_NAME = "elioo-http-client";

    /**
     * 30 s: below the 60 s idle timeout of Tomcat and common load balancers. A connection the other
     * side closes, or a load balancer or NAT drops without a word, is never handed to a call: the
     * call would fail at once (premature close) or only at the response timeout.
     */
    public static final Duration MAX_IDLE_TIME = Duration.ofSeconds(30);

    /** How often connections past their idle or life time are closed without waiting for a call. */
    public static final Duration EVICTION_INTERVAL = Duration.ofSeconds(30);

    /**
     * 5 min: every connection is reopened now and then, so behind a Kubernetes Service the calls
     * spread over pods that started later instead of staying pinned to the first ones.
     */
    public static final Duration MAX_LIFE_TIME = Duration.ofMinutes(5);

    private HttpClientPool() {
    }

    /**
     * The named pool. Its gauges ({@code reactor.netty.connection.provider.*}, tag {@code name}) are
     * on, so the pool's size can be measured, then adjusted (GUIDE §9 pool rule).
     */
    public static ConnectionProvider connectionProvider(HttpClientProperties properties, Duration maxIdleTime, Duration maxLifeTime) {
        return ConnectionProvider.builder(POOL_NAME)
                .maxConnections(properties.maxConnections())
                .pendingAcquireMaxCount(properties.pendingAcquireMaxCount())
                .pendingAcquireTimeout(properties.connectTimeout())
                .maxIdleTime(maxIdleTime)
                .maxLifeTime(maxLifeTime)
                .evictInBackground(EVICTION_INTERVAL)
                .metrics(true)
                .build();
    }

    public static HttpClient httpClient(ConnectionProvider connectionProvider, HttpClientProperties properties) {
        return HttpClient.create(connectionProvider)
                .compress(true)
                .proxyWithSystemProperties()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(properties.connectTimeout().toMillis()))
                .responseTimeout(properties.responseTimeout());
    }
}
