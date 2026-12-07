package com.elioo.appointment.core.logging;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;

import io.micrometer.context.ContextRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.contextpropagation.ObservationAwareBaggageThreadLocalAccessor;

/**
 * Baggage written into the Reactor context reaches the request's spans (GUIDE §7, accepted: P42).
 *
 * <p>{@code CallerContextFilter} writes the token's subject as {@code userId} baggage with
 * {@code ReactorBaggage.append}. Micrometer restores that baggage only through its
 * {@link ObservationAwareBaggageThreadLocalAccessor}, which Boot does not register: without it the
 * outbound {@code WebClient} call carries no {@code baggage} header. Registered here, Reactor opens
 * the baggage on the current span around every signal, on whichever thread runs it, and closes it
 * again on that same thread, as it does for the MDC keys ({@link ContextPropagationConfig}). Without
 * tracing (a slice test) there is no baggage to restore.
 */
@Configuration
public class BaggagePropagationConfig {

    public BaggagePropagationConfig(ObjectProvider<ObservationRegistry> observationRegistry, ObjectProvider<Tracer> tracer) {
        ObservationRegistry observations = observationRegistry.getIfAvailable();
        Tracer current = tracer.getIfAvailable();
        if (observations != null && current != null) {
            ContextRegistry.getInstance().registerThreadLocalAccessor(
                    new ObservationAwareBaggageThreadLocalAccessor(observations, current));
        }
    }
}
