package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import org.ff4j.core.Feature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.elioo.appointment.core.security.Caller;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FeatureProvider;
import dev.openfeature.sdk.Metadata;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.Value;
import dev.openfeature.sdk.exceptions.GeneralError;

/**
 * The route decision (P41, spec §4): default on; only an existing flag switches a released route
 * off (503), and an unreleased route stays a 404 until its flag exists and is on.
 */
@DisplayName("RouteGateRule")
class RouteGateRuleTest {

    private static final String FLAG = "route.POST./api/v1/meds/patient/appointments";
    private static final Caller A_PATIENT = new Caller("p1", Set.of("PATIENT"));
    private static final Caller A_DOCTOR = new Caller("d1", Set.of("DOCTOR"));

    private final FlagEngine engine = new FlagEngine(Clock.systemUTC());
    private final OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
    private Client client;

    @BeforeEach
    void register() {
        api.setProviderAndWait("meds", new Ff4jFlagProvider(engine));
        client = api.getClient("meds");
    }

    @AfterEach
    void shutdown() {
        api.shutdown();
    }

    private void load(Feature feature) {
        engine.replace(new FlagDocument(Map.of(feature.getUid(), feature), Map.of()));
    }

    @ParameterizedTest(name = "flag {0}, unreleased {1} -> {2}")
    @CsvSource({
        "none, false, ALLOW",
        "none, true,  UNRELEASED",
        "on,   false, ALLOW",
        "on,   true,  ALLOW",
        "off,  false, DISABLED",
        "off,  true,  UNRELEASED"
    })
    @DisplayName("{no flag, on, off} x {released, unreleased}")
    void decides(String flag, boolean unreleased, RouteDecision expected) {
        if (!"none".equals(flag)) {
            load(new Feature(FLAG, "on".equals(flag)));
        }

        assertThat(RouteGateRule.decide(client, FLAG, unreleased, A_PATIENT)).isEqualTo(expected);
    }

    @Test
    @DisplayName("the route flag is route.<METHOD>.<pattern>, the method upper-cased")
    void routeFlagName() {
        assertThat(RouteGateRule.routeFlag("post", "/api/v1/x/{id}")).isEqualTo("route.POST./api/v1/x/{id}");
        assertThat(RouteGateRule.routeFlag("GET", "/api/v1/x")).isEqualTo("route.GET./api/v1/x");
    }

    @Test
    @DisplayName("a pattern's shape writes every capture {}: plain, regex and catch-all alike")
    void patternShapeDropsVariableNames() {
        assertThat(RouteGateRule.patternShape("/api/v1/x/{id}")).isEqualTo(RouteGateRule.patternShape("/api/v1/x/{key}"));
        assertThat(RouteGateRule.patternShape("/api/v1/x/{id:\\d{3}}/y")).isEqualTo("/api/v1/x/{}/y");
        assertThat(RouteGateRule.patternShape("/api/v1/x/{*rest}")).isEqualTo("/api/v1/x/{}");
        assertThat(RouteGateRule.patternShape("/api/v1/x")).isEqualTo("/api/v1/x");
    }

    @Test
    @DisplayName("the caller decides a flag with a permission: a flag only narrows")
    void callerNarrowsThroughPermission() {
        load(new Feature(FLAG, true, null, null, List.of("DOCTOR")));

        assertThat(RouteGateRule.decide(client, FLAG, false, A_DOCTOR)).isEqualTo(RouteDecision.ALLOW);
        assertThat(RouteGateRule.decide(client, FLAG, false, A_PATIENT)).isEqualTo(RouteDecision.DISABLED);
        assertThat(RouteGateRule.decide(client, FLAG, false, null)).isEqualTo(RouteDecision.DISABLED);
    }

    @Test
    @DisplayName("a client whose domain has no provider reads as no flag, never as every flag off")
    void noProviderIsNoFlag() {
        Client unbound = api.getClient("other-service");

        assertThat(RouteGateRule.decide(unbound, FLAG, false, A_PATIENT)).isEqualTo(RouteDecision.ALLOW);
        assertThat(RouteGateRule.decide(unbound, FLAG, true, A_PATIENT)).isEqualTo(RouteDecision.UNRELEASED);
    }

    @Test
    @DisplayName("a provider that is not ready yet reads as no flag")
    void notReadyProviderIsNoFlag() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        api.setProvider("starting", new StubProvider() {
            @Override
            public void initialize(EvaluationContext context) throws Exception {
                release.await();
            }
        });
        Client starting = api.getClient("starting");
        try {
            assertThat(RouteGateRule.decide(starting, FLAG, false, A_PATIENT)).isEqualTo(RouteDecision.ALLOW);
            assertThat(RouteGateRule.decide(starting, FLAG, true, A_PATIENT)).isEqualTo(RouteDecision.UNRELEASED);
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("a provider that throws (GENERAL) reads as no flag, never as the flag off")
    void throwingProviderIsNoFlag() {
        api.setProviderAndWait("broken", new StubProvider() {
            @Override
            public ProviderEvaluation<Boolean> getBooleanEvaluation(String key, Boolean defaultValue,
                                                                    EvaluationContext ctx) {
                throw new GeneralError("broken on purpose");
            }
        });
        Client broken = api.getClient("broken");

        assertThat(RouteGateRule.decide(broken, FLAG, false, A_PATIENT)).isEqualTo(RouteDecision.ALLOW);
        assertThat(RouteGateRule.decide(broken, FLAG, true, A_PATIENT)).isEqualTo(RouteDecision.UNRELEASED);
    }

    /** A provider that answers nothing useful: each test overrides the one method it needs. */
    private static class StubProvider implements FeatureProvider {

        @Override
        public Metadata getMetadata() {
            return () -> "stub";
        }

        @Override
        public ProviderEvaluation<Boolean> getBooleanEvaluation(String key, Boolean defaultValue,
                                                                EvaluationContext ctx) {
            return ProviderEvaluation.<Boolean>builder().value(true).build();
        }

        @Override
        public ProviderEvaluation<String> getStringEvaluation(String key, String defaultValue, EvaluationContext ctx) {
            return ProviderEvaluation.<String>builder().value(defaultValue).build();
        }

        @Override
        public ProviderEvaluation<Integer> getIntegerEvaluation(String key, Integer defaultValue,
                                                                EvaluationContext ctx) {
            return ProviderEvaluation.<Integer>builder().value(defaultValue).build();
        }

        @Override
        public ProviderEvaluation<Double> getDoubleEvaluation(String key, Double defaultValue, EvaluationContext ctx) {
            return ProviderEvaluation.<Double>builder().value(defaultValue).build();
        }

        @Override
        public ProviderEvaluation<Value> getObjectEvaluation(String key, Value defaultValue, EvaluationContext ctx) {
            return ProviderEvaluation.<Value>builder().value(defaultValue).build();
        }
    }
}
