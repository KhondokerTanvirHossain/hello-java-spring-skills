package {{root}}.core.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;
import org.springframework.http.client.ReactorClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * Outbound HTTP (GUIDE §9): every outbound adapter builds its {@link RestClient} from this
 * {@link RestClient.Builder}, on Reactor Netty ({@link ReactorClientHttpRequestFactory}), never the
 * JDK {@code HttpClient}. The pool is named and sized from {@link HttpClientProperties}, never left
 * at Reactor Netty's own defaults (a size from the CPU count, a 45 s wait for a pooled connection,
 * no response timeout at all).
 *
 * <ul>
 *   <li>A call that finds the pool full and {@code pending-acquire-max-count} calls already queued
 *       fails at once.</li>
 *   <li>A queued call waits for a connection no longer than {@code connect-timeout}: getting a
 *       connection is part of connecting.</li>
 *   <li>A downstream that does not answer within {@code response-timeout} fails the call.</li>
 * </ul>
 *
 * Each failure reaches the adapter as Spring's {@code ResourceAccessException}; the adapter maps it to
 * {@code AppException(DOWNSTREAM_UNAVAILABLE)} behind its own timeout and circuit breaker
 * (accepted: P6). This is the one package where Reactor types are wired on the servlet stack.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HttpClientProperties.class)
public class HttpClientConfig {

    /** The pool's name, as Reactor Netty's logs and metrics show it. */
    public static final String POOL_NAME = "elioo-http-client";

    @Bean(destroyMethod = "dispose")
    public ConnectionProvider httpClientConnectionProvider(HttpClientProperties properties) {
        return ConnectionProvider.builder(POOL_NAME)
                .maxConnections(properties.maxConnections())
                .pendingAcquireMaxCount(properties.pendingAcquireMaxCount())
                .pendingAcquireTimeout(properties.connectTimeout())
                .build();
    }

    @Bean
    public ReactorClientHttpRequestFactory httpClientRequestFactory(ConnectionProvider httpClientConnectionProvider,
                                                                    HttpClientProperties properties) {
        HttpClient httpClient = HttpClient.create(httpClientConnectionProvider)
                .compress(true)
                .proxyWithSystemProperties()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(properties.connectTimeout().toMillis()))
                .responseTimeout(properties.responseTimeout());
        return new ReactorClientHttpRequestFactory(httpClient);
    }

    /**
     * A new builder per injection point, as Boot's own: Boot's customizers (JSON converters,
     * tracing) are applied, then this pool, so no customizer can swap the engine.
     */
    @Bean
    @Scope("prototype")
    public RestClient.Builder restClientBuilder(ReactorClientHttpRequestFactory httpClientRequestFactory,
                                                ObjectProvider<RestClientCustomizer> customizers) {
        RestClient.Builder builder = RestClient.builder();
        customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
        return builder.requestFactory(httpClientRequestFactory);
    }
}
