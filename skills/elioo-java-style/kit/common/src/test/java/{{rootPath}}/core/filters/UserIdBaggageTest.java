package {{root}}.core.filters;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;

/**
 * The {@code userId} a caller's W3C baggage claims, read only to compare with the token's subject
 * (GUIDE §7, accepted: P42): baggage never authenticates.
 */
@DisplayName("UserIdBaggage")
class UserIdBaggageTest {

    @Test
    @DisplayName("reads the userId entry among others")
    void readsUserId() {
        assertThat(UserIdBaggage.fromHeader("userId=u1,other=x")).contains("u1");
    }

    @Test
    @DisplayName("decodes a percent-encoded value")
    void decodesPercentEncoding() {
        assertThat(UserIdBaggage.fromHeader("userId=u%201")).contains("u 1");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"other=x", "userId=", ";;;"})
    @DisplayName("is empty when the entry is absent or blank, or the header is malformed")
    void absentOrMalformedIsEmpty(String header) {
        assertThat(UserIdBaggage.fromHeader(header)).isEmpty();
    }

    @Test
    @DisplayName("a caller's userId never enters the trace context; other entries do, and what is sent is unchanged")
    void callerUserIdIsNotExtracted() {
        TextMapPropagator propagator = UserIdBaggage.notExtracted(W3CBaggagePropagator.getInstance());

        Context extracted = propagator.extract(Context.root(), Map.of("baggage", "userId=other,tenant=t1"), MAP);

        assertThat(Baggage.fromContext(extracted).getEntryValue("userId")).isNull();
        assertThat(Baggage.fromContext(extracted).getEntryValue("tenant")).isEqualTo("t1");
        Map<String, String> sent = new HashMap<>();
        Context subject = Context.root().with(Baggage.builder().put("userId", "u1").build());
        propagator.inject(subject, sent, Map::put);
        assertThat(sent).containsEntry("baggage", "userId=u1");
        assertThat(propagator.fields()).isEqualTo(W3CBaggagePropagator.getInstance().fields());
    }

    private static final TextMapGetter<Map<String, String>> MAP = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };
}
