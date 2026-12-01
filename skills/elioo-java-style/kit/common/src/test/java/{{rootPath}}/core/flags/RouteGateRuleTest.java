package {{root}}.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.ff4j.core.Feature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import {{root}}.core.security.Caller;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.OpenFeatureAPI;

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
}
