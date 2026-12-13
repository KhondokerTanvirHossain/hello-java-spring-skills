package com.elioo.appointment.core.config;

import java.io.IOException;
import java.nio.charset.Charset;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.ReactorClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import reactor.netty.resources.ConnectionProvider;

/**
 * Outbound HTTP (GUIDE §9): every outbound adapter builds its {@link RestClient} from this
 * {@link RestClient.Builder}, on Reactor Netty ({@link ReactorClientHttpRequestFactory}), never the
 * JDK {@code HttpClient}. The pool is named and sized from {@link HttpClientProperties}, never left
 * at Reactor Netty's own defaults (a size from the CPU count, a 45 s wait for a pooled connection,
 * no response timeout at all, idle connections kept forever).
 *
 * <ul>
 *   <li>A call that finds the pool full and {@code pending-acquire-max-count} calls already queued
 *       fails at once.</li>
 *   <li>A queued call waits for a connection no longer than {@code connect-timeout}: getting a
 *       connection is part of connecting.</li>
 *   <li>A downstream that stays silent longer than {@code response-timeout} fails the call. It bounds
 *       the gap between reads, not the whole call: the total is the adapter's own timeout.</li>
 *   <li>A connection idle for {@link HttpClientPool#MAX_IDLE_TIME} or open for {@link HttpClientPool#MAX_LIFE_TIME} is closed,
 *       not handed to the next call.</li>
 * </ul>
 *
 * Each failure reaches the adapter as Spring's {@code ResourceAccessException}; the adapter maps it to
 * {@code AppException(DOWNSTREAM_UNAVAILABLE)} behind its own timeout and circuit breaker
 * (accepted: P6). An error status reaches it as a {@link RestClientResponseException} whose message
 * names the status, method and URI only, never the downstream's body ({@link #refuseErrorStatus}).
 * This is the one package where Reactor types are wired on the servlet stack.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HttpClientProperties.class)
public class HttpClientConfig {

    @Bean(destroyMethod = "dispose")
    public ConnectionProvider httpClientConnectionProvider(HttpClientProperties properties) {
        return HttpClientPool.connectionProvider(properties, HttpClientPool.MAX_IDLE_TIME, HttpClientPool.MAX_LIFE_TIME);
    }

    @Bean
    public ReactorClientHttpRequestFactory httpClientRequestFactory(ConnectionProvider httpClientConnectionProvider,
                                                                    HttpClientProperties properties) {
        return new ReactorClientHttpRequestFactory(HttpClientPool.httpClient(httpClientConnectionProvider, properties));
    }

    /**
     * A new builder per injection point, as Boot's own: Boot's customizers (JSON converters,
     * tracing) run first, then the pool and the error-status handler are set, so no Boot customizer
     * replaces them. The code that injects the builder still can: {@code .requestFactory(…)} on it
     * or {@code RestClientSsl.fromBundle(…)} leaves this pool, as does a client built any other way
     * ({@code RestClient.create()}, Boot's HTTP service clients). GUIDE §9 forbids each one.
     */
    @Bean
    @Scope("prototype")
    public RestClient.Builder restClientBuilder(ReactorClientHttpRequestFactory httpClientRequestFactory,
                                                ObjectProvider<RestClientCustomizer> customizers) {
        RestClient.Builder builder = RestClient.builder();
        customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
        return builder.requestFactory(httpClientRequestFactory)
                .defaultStatusHandler(HttpStatusCode::isError, HttpClientConfig::refuseErrorStatus);
    }

    /**
     * A 4xx or 5xx answer, as {@link HttpClientErrorException} or {@link HttpServerErrorException}
     * (the status's own subclass, such as {@code NotFound}). The message is the status, method and
     * URI, as {@code WebClientResponseException}'s on the reactive stack (F14). Spring's default
     * handler puts the whole response body in the message, and the adapter logs the exception with
     * its message (D17): a body that carries personal or health data would reach the logs (P30,
     * P33). The body and headers stay on the exception for a caller that gives a status a meaning
     * ({@code getResponseBodyAsString()}); they never reach a log line through the message.
     */
    static void refuseErrorStatus(HttpRequest request, ClientHttpResponse response) throws IOException {
        HttpStatusCode status = response.getStatusCode();
        HttpStatus known = HttpStatus.resolve(status.value());
        String message = status.value() + (known == null ? "" : " " + known.getReasonPhrase())
                + " from " + request.getMethod() + " " + request.getURI();
        String statusText = response.getStatusText();
        HttpHeaders headers = response.getHeaders();
        byte[] body = response.getBody().readAllBytes();
        MediaType contentType = headers.getContentType();
        Charset charset = contentType == null ? null : contentType.getCharset();
        if (status.is4xxClientError()) {
            throw HttpClientErrorException.create(message, status, statusText, headers, body, charset);
        }
        throw HttpServerErrorException.create(message, status, statusText, headers, body, charset);
    }
}
