package {{root}}.{{feature}}.adapter.out.api;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.support.ContextPropagatingTaskDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.out.api.client.{{Remote}}Client;
import {{root}}.{{feature}}.adapter.out.api.dto.{{Remote}}{{Feature}}Dto;
import {{root}}.{{feature}}.application.port.out.{{Remote}}ClientPort;
import {{root}}.{{feature}}.domain.{{Feature}};

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Outbound HTTP adapter for {{Remote}}.
 *
 * <p>{@code client/} speaks the wire format in {@code dto/}, on the kit's {@code RestClient.Builder}
 * (GUIDE §9); this class maps it to domain types and owns the timeout and the circuit breaker
 * (accepted: P6). A failure is logged here, once, with the exception, and becomes
 * {@code AppException(DOWNSTREAM_UNAVAILABLE)}.
 *
 * <p>The timeout bounds the whole call. The pool's {@code response-timeout} bounds only each silence
 * between reads, so a downstream that trickles its reply would hold the request for as long as it
 * likes. The call runs on its own virtual thread, which carries the request's trace and log context;
 * past the timeout it is interrupted, which cancels the exchange, and the request goes on without it.
 */
@Component
@Slf4j
public class {{Remote}}ClientAdapter implements {{Remote}}ClientPort {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final {{Remote}}Client client;
    private final CircuitBreaker circuitBreaker;
    private final Duration timeout;
    private final SimpleAsyncTaskExecutor calls;

    @Autowired
    public {{Remote}}ClientAdapter({{Remote}}Client client, CircuitBreakerRegistry circuitBreakerRegistry) {
        this(client, circuitBreakerRegistry, TIMEOUT);
    }

    /** With another timeout: tests. */
    {{Remote}}ClientAdapter({{Remote}}Client client, CircuitBreakerRegistry circuitBreakerRegistry, Duration timeout) {
        this.client = client;
        this.circuitBreaker = circuitBreakerRegistry.circuitBreaker("{{Remote}}");
        this.timeout = timeout;
        this.calls = new SimpleAsyncTaskExecutor("{{Remote}}-call-");
        this.calls.setVirtualThreads(true);
        this.calls.setTaskDecorator(new ContextPropagatingTaskDecorator());   // the trace follows the call
    }

    // To cache this call (GUIDE §9, Caching and read models). There is no cache until you add one:
    // only where the data changes rarely, no event of it reaches this service, and a few minutes'
    // staleness is acceptable.
    //   1. Take the kit's CachedLookups in the constructor; name the cache after the remote, in
    //      kebab-case ("<remote>" below):
    //          public {{Remote}}ClientAdapter({{Remote}}Client client, CircuitBreakerRegistry circuitBreakerRegistry,
    //                  CachedLookups cachedLookups) {
    //              …
    //              this.cache = cachedLookups.create("<remote>");   // CachedLookup<Key, List<{{Remote}}{{Feature}}Dto>>
    //          }
    //      The package-private test constructor takes CachedLookups too.
    //   2. Wrap the breaker call, inside the try, keyed by everything the call depends on
    //      (record Key(String {{ownerCamel}}Id, Instant since)). A key that changes on every call (a
    //      `since` computed from now) never hits: cache only calls whose key repeats. An empty list
    //      is not cached:
    //          List<{{Remote}}{{Feature}}Dto> found = cache.get(new Key({{ownerCamel}}Id, since), key -> Optional
    //                          .ofNullable(circuitBreaker.executeSupplier(() -> withinTimeout(
    //                                  () -> client.fetchSince(key.{{ownerCamel}}Id(), key.since()))))
    //                          .filter(dtos -> !dtos.isEmpty()))
    //                  .orElse(List.of());
    //   3. Set its size and expiry in application.properties, or the service refuses to start:
    //          elioo.cache.<remote>.max-size=10000
    //          elioo.cache.<remote>.expire-after-write=5m
    //      A value older than that answers only a transient failure, for serve-stale-for (1h by default).
    //   4. The comment at the cache says what it caches and why it may be that stale.
    @Override
    public List<{{Feature}}> fetchSince(String {{ownerCamel}}Id, Instant since) {
        log.debug("Fetching from {{Remote}}: {{ownerCamel}}Id={}, since={}", {{ownerCamel}}Id, since);
        try {
            List<{{Feature}}> fetched = circuitBreaker
                    .executeSupplier(() -> withinTimeout(() -> client.fetchSince({{ownerCamel}}Id, since)))
                    .stream()
                    .map({{Remote}}{{Feature}}Dto::toDomain)
                    .toList();
            log.debug("Fetched from {{Remote}}: {{ownerCamel}}Id={}, count={}", {{ownerCamel}}Id, fetched.size());
            return fetched;
        } catch (RuntimeException e) {
            // Every transport failure arrives as Spring's RestClientException (Reactor Netty's own
            // exceptions are its cause): a full pool, a refused connection, an error status, a
            // silence past the response timeout, and this adapter's timeout. An open circuit is
            // CallNotPermittedException, refused without calling. Anything else, a reply the domain
            // refuses ({{Remote}}{{Feature}}Dto.toDomain) included, means the remote is not usable:
            // the same answer the reactive adapter gives for every error.
            log.error("{{Remote}} call failed: {{ownerCamel}}Id={}", {{ownerCamel}}Id, e);
            throw new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "{{Remote}} unavailable", e);
        }
    }

    /**
     * The call on its own virtual thread, for at most the timeout. The request's MDC is copied in
     * and cleared after (GUIDE §7); the task decorator restores the trace, so the outbound request
     * carries it.
     */
    private <T> T withinTimeout(Supplier<T> call) {
        Map<String, String> logContext = MDC.getCopyOfContextMap();
        Future<T> running = calls.submit(() -> {
            if (logContext != null) {
                MDC.setContextMap(logContext);
            }
            try {
                return call.get();
            } finally {
                MDC.clear();
            }
        });
        try {
            return running.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            running.cancel(true);
            throw new ResourceAccessException("{{Remote}} gave no complete answer within " + timeout);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            if (e.getCause() instanceof Error error) {
                throw error;   // the JVM's trouble, not the remote's: never DOWNSTREAM_UNAVAILABLE
            }
            throw new IllegalStateException("{{Remote}} call failed", e.getCause());
        } catch (InterruptedException e) {
            running.cancel(true);
            Thread.currentThread().interrupt();
            throw new ResourceAccessException("Interrupted while waiting for {{Remote}}");
        }
    }
}
