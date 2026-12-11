package com.elioo.appointment.core.config;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.reactive.ServerHttpRequest;

import com.elioo.appointment.core.filters.UserIdBaggage;

import io.opentelemetry.context.propagation.ContextPropagators;

/**
 * An HTTP caller's {@code userId} and {@code tenantId} baggage never enters a request's trace context (GUIDE §7,
 * accepted: P42): Boot's propagators, as Boot builds them from {@code management.tracing.*}, are
 * wrapped so that reading an inbound request (the server observation hands the propagator the
 * {@link ServerHttpRequest}) drops those two entries ({@link UserIdBaggage#notExtracted}). The token's
 * subject, put by {@code CallerContextFilter} after authentication, is the only {@code userId} a
 * request logs and sends on; the filter itself re-reads the caller's header for one case, a trusted
 * service token (P42), which keeps the {@code userId} it was sent. Every other carrier keeps it: a Kafka listener has no token, and
 * continues the producer's {@code userId}. Without tracing (a slice test) there is nothing to wrap.
 */
@Configuration(proxyBeanMethods = false)
public class BaggageConfig {

    @Bean
    static BeanPostProcessor callerUserIdBaggageNotExtracted() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof ContextPropagators propagators) {
                    return ContextPropagators.create(
                            UserIdBaggage.notExtracted(propagators.getTextMapPropagator(), ServerHttpRequest.class));
                }
                return bean;
            }
        };
    }
}
