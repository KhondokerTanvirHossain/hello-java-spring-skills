package com.elioo.appointment.core.filters;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;

/**
 * The {@code userId} a caller's W3C {@code baggage} header claims (GUIDE §7, accepted: P42).
 *
 * <p>Baggage is logging only. After authentication the token's subject is put into baggage as
 * {@code userId} ({@code CallerContextFilter} on the reactive stack, {@code CallerBaggageFilter} on
 * the servlet stack), so it reaches the MDC and every outbound call; the value read here is only
 * compared with that subject. When they differ the token wins, and {@code CallerContextFilter} logs
 * {@link #WARNING} once, without either value: the subject is already the line's {@code userId}, and
 * the caller's claim is not logged. Baggage never authenticates and never authorizes.
 *
 * <p>So an HTTP caller's claim never enters the request's trace context either
 * ({@link #notExtracted}): extracted, it would reach the MDC through the baggage correlation field
 * before authentication (a request without a token would log the claimed {@code userId}), come back
 * whenever a span opened before authentication is current again (the handler's own line), and be sent
 * on downstream when no token replaced it. Only an inbound HTTP request has a token to win. Any other
 * carrier (a Kafka record, an outbox row's stored headers) keeps its {@code userId}: a consumer has no
 * token, and the producer's baggage is the only {@code userId} its lines can carry.
 */
public final class UserIdBaggage {

    /** The one WARN a request logs when its baggage names another {@code userId} than its token. */
    public static final String WARNING = "Baggage userId differs from the token's subject; the token wins";

    private static final TextMapGetter<String> HEADER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String carrier) {
            return List.of(HeaderNames.BAGGAGE);
        }

        @Override
        public String get(String carrier, String key) {
            return HeaderNames.BAGGAGE.equals(key) ? carrier : null;
        }
    };

    private UserIdBaggage() {
    }

    /**
     * The service's propagator, except that reading an inbound HTTP request (a carrier of type
     * serverRequest: the stack's server request) drops its {@code userId} and {@code tenantId} baggage entries (P51): only the
     * token's subject, put after authentication, is ever the request's {@code userId} baggage. Every
     * other carrier, every other entry, and everything sent downstream are unchanged.
     */
    public static TextMapPropagator notExtracted(TextMapPropagator propagator, Class<?> serverRequest) {
        return new TextMapPropagator() {
            @Override
            public Collection<String> fields() {
                return propagator.fields();
            }

            @Override
            public <C> void inject(Context context, C carrier, TextMapSetter<C> setter) {
                propagator.inject(context, carrier, setter);
            }

            @Override
            public <C> Context extract(Context context, C carrier, TextMapGetter<C> getter) {
                Context extracted = propagator.extract(context, carrier, getter);
                Baggage baggage = Baggage.fromContext(extracted);
                if (!serverRequest.isInstance(carrier)
                        || (baggage.getEntryValue(MDCKeys.USER_ID) == null && baggage.getEntryValue(MDCKeys.TENANT_ID) == null)) {
                    return extracted;
                }
                return extracted.with(baggage.toBuilder().remove(MDCKeys.USER_ID).remove(MDCKeys.TENANT_ID).build());
            }
        };
    }

    /** The userId entry of a W3C baggage header, decoded; empty when absent, blank or the header is malformed. */
    public static Optional<String> fromHeader(String baggageHeader) {
        if (baggageHeader == null || baggageHeader.isBlank()) {
            return Optional.empty();
        }
        Context extracted = W3CBaggagePropagator.getInstance().extract(Context.root(), baggageHeader, HEADER);
        return Optional.ofNullable(Baggage.fromContext(extracted).getEntryValue(MDCKeys.USER_ID))
                .filter(userId -> !userId.isBlank());
    }
}
