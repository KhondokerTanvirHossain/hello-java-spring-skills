package com.elioo.gateway.trace;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.filter.headers.observation.GatewayObservationConvention;
import org.springframework.cloud.gateway.filter.headers.observation.ObservedRequestHttpHeadersFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.context.propagation.TextMapPropagator;

/**
 * Boot's OpenTelemetry auto-configuration builds the propagators from every {@link TextMapPropagator}
 * bean, and adds its own W3C one only when there is none; this bean is the one, so nothing a client
 * sends is extracted.
 *
 * <p>Spring Cloud Gateway's observed-request filter starts the upstream call's span: it removes every
 * propagation field from the outgoing headers, {@code baggage} included, then injects the trace
 * context. It has no order of its own, so it would tie with {@link BaggageHeadersFilter} and could run
 * after it, removing the {@code userId} baggage. This one replaces the auto-configured filter (which
 * stands back when one exists) and runs just before {@link BaggageHeadersFilter}.
 */
@Configuration
public class TraceConfig {

    @Bean
    public TextMapPropagator injectOnlyPropagator() {
        return new InjectOnlyPropagator();
    }

    @Bean
    @ConditionalOnProperty(name = "spring.cloud.gateway.server.webflux.observability.enabled", matchIfMissing = true)
    public ObservedRequestHttpHeadersFilter observedRequestHttpHeadersFilter(ObservationRegistry registry,
            ObjectProvider<GatewayObservationConvention> convention) {
        return new OrderedObservedRequestHttpHeadersFilter(registry, convention.getIfAvailable());
    }

    /** The observed-request filter, one place ahead of {@link BaggageHeadersFilter}. */
    static final class OrderedObservedRequestHttpHeadersFilter extends ObservedRequestHttpHeadersFilter
            implements Ordered {

        OrderedObservedRequestHttpHeadersFilter(ObservationRegistry registry, GatewayObservationConvention convention) {
            super(registry, convention);
        }

        @Override
        public int getOrder() {
            return BaggageHeadersFilter.ORDER - 1;
        }
    }
}
