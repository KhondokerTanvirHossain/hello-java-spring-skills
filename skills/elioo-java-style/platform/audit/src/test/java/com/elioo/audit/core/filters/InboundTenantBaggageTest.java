package com.elioo.audit.core.filters;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;

/**
 * The audit's own case of the kit's {@link UserIdBaggage} (P51): an HTTP caller's {@code tenantId} baggage never enters a
 * console request's trace context, alone or with a {@code userId}; a carrier that is no HTTP request keeps it. The kit
 * proves it end to end in its integration tests; {@code UserIdBaggageTest} here is the kit's copy, which covers the
 * {@code userId} only.
 */
@DisplayName("UserIdBaggage, tenantId")
class InboundTenantBaggageTest {

    private final TextMapPropagator propagator =
            UserIdBaggage.notExtracted(W3CBaggagePropagator.getInstance(), Request.class);

    @Test
    @DisplayName("an HTTP caller's tenantId is dropped, alone or beside a userId; other entries stay")
    void httpCallerTenantIdIsNotExtracted() {
        Baggage alone = Baggage.fromContext(propagator.extract(Context.root(),
                new Request("tenantId=other-tenant,purpose=p1"), Request.GETTER));
        Baggage both = Baggage.fromContext(propagator.extract(Context.root(),
                new Request("userId=u1,tenantId=other-tenant"), Request.GETTER));

        assertThat(alone.getEntryValue(MDCKeys.TENANT_ID)).isNull();
        assertThat(alone.getEntryValue("purpose")).isEqualTo("p1");
        assertThat(both.getEntryValue(MDCKeys.TENANT_ID)).isNull();
        assertThat(both.getEntryValue(MDCKeys.USER_ID)).isNull();
    }

    @Test
    @DisplayName("any other carrier (a Kafka record's headers) keeps its tenantId")
    void otherCarriersKeepTenantId() {
        Baggage kept = Baggage.fromContext(propagator.extract(Context.root(), Map.of("baggage", "tenantId=t1"),
                new TextMapGetter<Map<String, String>>() {
                    @Override
                    public Iterable<String> keys(Map<String, String> carrier) {
                        return carrier.keySet();
                    }

                    @Override
                    public String get(Map<String, String> carrier, String key) {
                        return carrier == null ? null : carrier.get(key);
                    }
                }));

        assertThat(kept.getEntryValue(MDCKeys.TENANT_ID)).isEqualTo("t1");
    }

    /** Stands for the servlet request: the one carrier whose entries are dropped. */
    private record Request(String baggage) {

        static final TextMapGetter<Request> GETTER = new TextMapGetter<>() {
            @Override
            public Iterable<String> keys(Request carrier) {
                return List.of("baggage");
            }

            @Override
            public String get(Request carrier, String key) {
                return carrier == null || !"baggage".equals(key) ? null : carrier.baggage();
            }
        };
    }
}
