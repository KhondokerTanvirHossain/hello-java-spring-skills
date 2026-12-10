package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.ff4j.core.Feature;
import org.ff4j.strategy.WhiteListStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.security.Caller;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.Reason;
import dev.openfeature.sdk.Value;

/**
 * The OpenFeature provider over the local ff4j (P41, spec §5.1): features answer boolean flags,
 * properties answer string flags, a flag the snapshot lacks answers the caller's default with
 * {@code FLAG_NOT_FOUND}, and the caller travels as targeting key and roles.
 */
@DisplayName("Ff4jFlagProvider")
class Ff4jFlagProviderTest {

    private static final Caller A_DOCTOR = new Caller("d1", Set.of("DOCTOR"));
    private static final Caller A_PATIENT = new Caller("p1", Set.of("PATIENT"));

    private final FlagEngine engine = new FlagEngine(Clock.systemUTC());
    private final Ff4jFlagProvider provider = new Ff4jFlagProvider(engine);
    private final OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
    private Client client;

    @BeforeEach
    void register() {
        api.setProviderAndWait("meds", provider);
        client = api.getClient("meds");
    }

    @AfterEach
    void shutdown() {
        api.shutdown();
    }

    private void load(List<Feature> features, Map<String, String> properties) {
        Map<String, Feature> byUid = new LinkedHashMap<>();
        features.forEach(feature -> byUid.put(feature.getUid(), feature));
        engine.replace(new FlagDocument(byUid, properties));
    }

    @Test
    @DisplayName("a feature in the snapshot answers the boolean flag")
    void booleanFound() {
        load(List.of(new Feature("route.GET./x", true), new Feature("route.GET./y", false)), Map.of());

        FlagEvaluationDetails<Boolean> on = client.getBooleanDetails("route.GET./x", false);
        FlagEvaluationDetails<Boolean> off = client.getBooleanDetails("route.GET./y", true);

        assertThat(on.getValue()).isTrue();
        assertThat(on.getErrorCode()).isNull();
        assertThat(on.getReason()).isEqualTo(Reason.TARGETING_MATCH.name());
        assertThat(off.getValue()).isFalse();
        assertThat(off.getErrorCode()).isNull();
    }

    @Test
    @DisplayName("a feature the snapshot lacks answers the default with FLAG_NOT_FOUND")
    void booleanNotFound() {
        FlagEvaluationDetails<Boolean> details = client.getBooleanDetails("route.GET./x", true);

        assertThat(details.getValue()).isTrue();
        assertThat(details.getErrorCode()).isEqualTo(ErrorCode.FLAG_NOT_FOUND);
        assertThat(details.getReason()).isEqualTo(Reason.ERROR.name());
    }

    @Test
    @DisplayName("a property in the snapshot answers the string flag")
    void stringFound() {
        load(List.of(), Map.of("meds.appointment.cancellation", "plain"));

        FlagEvaluationDetails<String> details = client.getStringDetails("meds.appointment.cancellation", "refund");

        assertThat(details.getValue()).isEqualTo("plain");
        assertThat(details.getVariant()).isEqualTo("plain");
        assertThat(details.getErrorCode()).isNull();
    }

    @Test
    @DisplayName("a property the snapshot lacks answers the default with FLAG_NOT_FOUND")
    void stringNotFound() {
        FlagEvaluationDetails<String> details = client.getStringDetails("meds.appointment.cancellation", "refund");

        assertThat(details.getValue()).isEqualTo("refund");
        assertThat(details.getErrorCode()).isEqualTo(ErrorCode.FLAG_NOT_FOUND);
    }

    @Test
    @DisplayName("the caller's roles reach ff4j's permissions: a permission narrows, anonymous is off")
    void callerRolesReachPermissions() {
        load(List.of(new Feature("notes", true, null, null, List.of("DOCTOR"))), Map.of());

        assertThat(client.getBooleanValue("notes", true, Ff4jFlagProvider.contextOf(A_DOCTOR))).isTrue();
        assertThat(client.getBooleanValue("notes", true, Ff4jFlagProvider.contextOf(A_PATIENT))).isFalse();
        assertThat(client.getBooleanValue("notes", true, Ff4jFlagProvider.contextOf(null))).isFalse();
    }

    @Test
    @DisplayName("the caller's id reaches ff4j's strategies: a whitelist lets only the listed id in")
    void callerIdReachesStrategies() {
        load(List.of(new Feature("beta", true, null, null, null, new WhiteListStrategy("d1"))), Map.of());

        assertThat(client.getBooleanValue("beta", false, Ff4jFlagProvider.contextOf(A_DOCTOR))).isTrue();
        assertThat(client.getBooleanValue("beta", true, Ff4jFlagProvider.contextOf(A_PATIENT))).isFalse();
    }

    @Test
    @DisplayName("the context contract: targeting key = user id, attribute 'roles' = the role names")
    void contextContract() {
        load(List.of(new Feature("notes", true, null, null, List.of("DOCTOR"))), Map.of());
        EvaluationContext byHand = new ImmutableContext("d1",
                Map.of(Ff4jFlagProvider.ROLES, new Value(List.of(new Value("DOCTOR")))));

        assertThat(provider.getBooleanEvaluation("notes", false, byHand).getValue()).isTrue();
        assertThat(Ff4jFlagProvider.contextOf(A_DOCTOR).getTargetingKey()).isEqualTo("d1");
        assertThat(Ff4jFlagProvider.contextOf(A_DOCTOR).getValue(Ff4jFlagProvider.ROLES).asList())
                .extracting(Value::asString).containsExactly("DOCTOR");
        assertThat(Ff4jFlagProvider.contextOf(null).getTargetingKey()).isNull();
    }

    @Test
    @DisplayName("the caller's tenant travels as the attribute 'tenantId' and reaches the tenant override")
    void contextCarriesTenant() {
        load(List.of(new Feature("x", true)), Map.of("tenant.beta.x", "false"));
        Caller beta = new Caller("u2", Set.of(), "beta");

        assertThat(Ff4jFlagProvider.contextOf(beta).getValue(Ff4jFlagProvider.TENANT_ID).asString()).isEqualTo("beta");
        assertThat(Ff4jFlagProvider.contextOf(A_DOCTOR).getValue(Ff4jFlagProvider.TENANT_ID)).isNull();
        assertThat(client.getBooleanValue("x", true, Ff4jFlagProvider.contextOf(beta))).isFalse();
        assertThat(client.getBooleanValue("x", false, Ff4jFlagProvider.contextOf(new Caller("u1", Set.of(), "alpha"))))
                .isTrue();
        assertThat(client.getBooleanValue("x", false, Ff4jFlagProvider.contextOf(A_DOCTOR))).isTrue();
    }

    @Test
    @DisplayName("a tenant attribute that is not a slug is ignored: the global state applies")
    void tenantAttributeThatIsNotASlugIsIgnored() {
        load(List.of(new Feature("x", true)), Map.of("tenant.beta.x", "false"));
        EvaluationContext odd = new ImmutableContext("u1", Map.of(Ff4jFlagProvider.TENANT_ID, new Value("Not A Slug!")));

        assertThat(provider.getBooleanEvaluation("x", false, odd).getValue()).isTrue();
    }

    @Test
    @DisplayName("ff4j flags are booleans or strings: other types answer the default with TYPE_MISMATCH")
    void otherTypesAreAMismatch() {
        load(List.of(new Feature("n", true)), Map.of("n", "1"));

        ProviderEvaluation<Integer> integer = provider.getIntegerEvaluation("n", 7, new ImmutableContext());
        ProviderEvaluation<Double> decimal = provider.getDoubleEvaluation("n", 0.5, new ImmutableContext());
        ProviderEvaluation<Value> object = provider.getObjectEvaluation("n", new Value("x"), new ImmutableContext());

        assertThat(integer.getValue()).isEqualTo(7);
        assertThat(integer.getErrorCode()).isEqualTo(ErrorCode.TYPE_MISMATCH);
        assertThat(decimal.getValue()).isEqualTo(0.5);
        assertThat(decimal.getErrorCode()).isEqualTo(ErrorCode.TYPE_MISMATCH);
        assertThat(object.getValue().asString()).isEqualTo("x");
        assertThat(object.getErrorCode()).isEqualTo(ErrorCode.TYPE_MISMATCH);
        assertThat(provider.getMetadata().getName()).isEqualTo("ff4j");
    }
}
