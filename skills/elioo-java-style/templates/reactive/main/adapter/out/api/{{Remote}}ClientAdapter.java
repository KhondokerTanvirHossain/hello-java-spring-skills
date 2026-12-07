package {{root}}.{{feature}}.adapter.out.api;

import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Component;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.out.api.client.{{Remote}}Client;
import {{root}}.{{feature}}.adapter.out.api.dto.{{Remote}}{{Feature}}Dto;
import {{root}}.{{feature}}.application.port.out.{{Remote}}ClientPort;
import {{root}}.{{feature}}.domain.{{Feature}};

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

/**
 * Outbound HTTP adapter for {{Remote}}.
 *
 * <p>{@code client/} speaks the wire format in {@code dto/}; this class maps it to domain types
 * and owns the timeout and the circuit breaker. A failure is logged here, once, with the
 * exception, and becomes {@code AppException(DOWNSTREAM_UNAVAILABLE)}.
 */
@Component
@Slf4j
public class {{Remote}}ClientAdapter implements {{Remote}}ClientPort {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final {{Remote}}Client client;
    private final CircuitBreaker circuitBreaker;

    public {{Remote}}ClientAdapter({{Remote}}Client client, CircuitBreakerRegistry circuitBreakerRegistry) {
        this.client = client;
        this.circuitBreaker = circuitBreakerRegistry.circuitBreaker("{{Remote}}");
    }

    // To cache this call (GUIDE §9, Caching and read models). There is no cache until you add one:
    // only where the data changes rarely, no event of it reaches this service, and a few minutes'
    // staleness is acceptable.
    //   1. Take the kit's ReactiveCachedLookups (the reactive CachedLookups) in the constructor; name
    //      the cache after the remote, in kebab-case ("<remote>" below):
    //          public {{Remote}}ClientAdapter({{Remote}}Client client, CircuitBreakerRegistry circuitBreakerRegistry,
    //                  ReactiveCachedLookups cachedLookups) {
    //              …
    //              this.cache = cachedLookups.create("<remote>");   // ReactiveCachedLookup<Key, List<{{Remote}}{{Feature}}Dto>>
    //          }
    //   2. Wrap the breaker call, keyed by everything the call depends on
    //      (record Key(String {{ownerCamel}}Id, Instant since)). A key that changes on every call (a
    //      `since` computed from now) never hits: cache only calls whose key repeats. An empty list
    //      is not cached:
    //          return cache.get(new Key({{ownerCamel}}Id, since), key -> client.fetchSince(key.{{ownerCamel}}Id(), key.since())
    //                          .timeout(TIMEOUT)
    //                          .transformDeferred(CircuitBreakerOperator.of(circuitBreaker))
    //                          .collectList()
    //                          .filter(dtos -> !dtos.isEmpty()))
    //                  .flatMapMany(Flux::fromIterable)
    //                  .map({{Remote}}{{Feature}}Dto::toDomain)
    //                  … (the logging and onErrorMap below, unchanged)
    //   3. Set its size and expiry in application.properties, or the service refuses to start:
    //          elioo.cache.<remote>.max-size=10000
    //          elioo.cache.<remote>.expire-after-write=5m
    //      A value older than that answers only a transient failure, for serve-stale-for (1h by default).
    //   4. The comment at the cache says what it caches and why it may be that stale.
    @Override
    public Flux<{{Feature}}> fetchSince(String {{ownerCamel}}Id, Instant since) {
        log.debug("Fetching from {{Remote}}: {{ownerCamel}}Id={}, since={}", {{ownerCamel}}Id, since);

        return client.fetchSince({{ownerCamel}}Id, since)
                .timeout(TIMEOUT)
                .transformDeferred(CircuitBreakerOperator.of(circuitBreaker))
                .map({{Remote}}{{Feature}}Dto::toDomain)
                .doOnComplete(() -> log.debug("Fetched from {{Remote}}: {{ownerCamel}}Id={}", {{ownerCamel}}Id))
                .doOnError(e -> log.error("{{Remote}} call failed: {{ownerCamel}}Id={}", {{ownerCamel}}Id, e))
                .onErrorMap(e -> new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "{{Remote}} unavailable", e));
    }
}
