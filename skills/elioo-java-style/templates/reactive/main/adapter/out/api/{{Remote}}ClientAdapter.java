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
