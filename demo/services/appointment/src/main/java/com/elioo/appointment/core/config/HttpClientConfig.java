package com.elioo.appointment.core.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.netty.resources.ConnectionProvider;

/**
 * Outbound HTTP (GUIDE §9): every outbound adapter builds its {@link WebClient} from Boot's
 * {@link WebClient.Builder}, which takes the {@link ClientHttpConnector} below, so its calls run on
 * the kit's named pool. The pool is named and sized from {@link HttpClientProperties}, never left at
 * Reactor Netty's own defaults (a size from the CPU count, a 45 s wait for a pooled connection, no
 * response timeout at all, idle connections kept forever). See {@link HttpClientPool} for what each
 * setting does.
 *
 * <ul>
 *   <li>A call that finds the pool full and {@code pending-acquire-max-count} calls already queued
 *       fails at once, as a {@code WebClientRequestException} caused by
 *       {@code PoolAcquirePendingLimitException}.</li>
 *   <li>A queued call waits for a connection no longer than {@code connect-timeout}.</li>
 *   <li>A downstream that stays silent longer than {@code response-timeout} fails the call. It bounds
 *       the gap between reads, not the whole call: the total is the adapter's own timeout.</li>
 * </ul>
 *
 * Each failure reaches the adapter as a {@code WebClientRequestException}; the adapter maps it to
 * {@code AppException(DOWNSTREAM_UNAVAILABLE)} behind its own timeout and circuit breaker
 * (accepted: P6). A client built any other way ({@code WebClient.create()}, a connector of its own)
 * leaves this pool, and GUIDE §9 forbids it. The flag refresher keeps its own {@code elioo-flags} pool.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HttpClientProperties.class)
public class HttpClientConfig {

    @Bean(destroyMethod = "dispose")
    public ConnectionProvider httpClientConnectionProvider(HttpClientProperties properties) {
        return HttpClientPool.connectionProvider(properties, HttpClientPool.MAX_IDLE_TIME, HttpClientPool.MAX_LIFE_TIME);
    }

    @Bean
    public ClientHttpConnector httpClientConnector(ConnectionProvider httpClientConnectionProvider,
                                                   HttpClientProperties properties) {
        return new ReactorClientHttpConnector(HttpClientPool.httpClient(httpClientConnectionProvider, properties));
    }
}
