package com.elioo.gateway.trace;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.opentelemetry.context.propagation.TextMapPropagator;

/**
 * Boot's OpenTelemetry auto-configuration builds the propagators from every {@link TextMapPropagator}
 * bean, and adds its own W3C one only when there is none; this bean is the one, so nothing a client
 * sends is extracted.
 */
@Configuration
public class TraceConfig {

    @Bean
    public TextMapPropagator injectOnlyPropagator() {
        return new InjectOnlyPropagator();
    }
}
