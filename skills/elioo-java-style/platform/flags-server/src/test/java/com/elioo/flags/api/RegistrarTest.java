package com.elioo.flags.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import org.ff4j.core.Feature;
import org.ff4j.property.Property;
import org.ff4j.property.PropertyString;
import org.ff4j.property.store.InMemoryPropertyStore;
import org.ff4j.store.InMemoryFeatureStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

import com.elioo.flags.api.RegistrationRequest.Route;
import com.elioo.flags.api.RegistrationRequest.Switch;
import com.elioo.flags.audit.AuditTrail;
import com.elioo.flags.core.util.exception.AppException;
import com.elioo.flags.core.validation.ErrorCode;
import com.elioo.flags.store.RegisteredFlags;
import com.elioo.flags.store.RegisteredFlags.Kind;

@DisplayName("Registrar: create-only registration with the release rule")
class RegistrarTest {

    private static final String SERVICE = "appointments";
    private static final String ROUTE = "route.GET./api/v1/appointments";
    private static final String SWITCH = "appointments.cancellation";
    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");

    private final InMemoryFeatureStore features = new InMemoryFeatureStore();
    private final InMemoryPropertyStore properties = new InMemoryPropertyStore();
    private final RegisteredFlags registered = mock(RegisteredFlags.class);
    private final AuditTrail audit = mock(AuditTrail.class);
    private final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    private final Registrar registrar = new Registrar(features, properties, registered, audit,
            TransactionOperations.withoutTransaction(), jdbc, Clock.fixed(NOW, ZoneOffset.UTC));

    /** The property's fixed values, as strings. */
    private static List<String> fixedValues(Property<?> property) {
        return property.getFixedValues().stream().map(String::valueOf).toList();
    }

    private static RegistrationRequest routes(Route... routes) {
        return new RegistrationRequest(SERVICE, List.of(routes), List.of());
    }

    private static RegistrationRequest switches(Switch... switches) {
        return new RegistrationRequest(SERVICE, List.of(), List.of(switches));
    }

    @Test
    @DisplayName("a missing released route is created on")
    void missingReleasedRouteIsCreatedOn() {
        registrar.register(routes(new Route(ROUTE, true)));

        assertThat(features.read(ROUTE).isEnable()).isTrue();
    }

    @Test
    @DisplayName("a missing unreleased route is created off")
    void missingUnreleasedRouteIsCreatedOff() {
        registrar.register(routes(new Route(ROUTE, false)));

        assertThat(features.read(ROUTE).isEnable()).isFalse();
    }

    @Test
    @DisplayName("a route is created in its service's group")
    void routeIsCreatedInTheServicesGroup() {
        registrar.register(routes(new Route(ROUTE, true)));

        assertThat(features.read(ROUTE).getGroup()).isEqualTo(SERVICE);
        assertThat(features.readGroup(SERVICE)).containsOnlyKeys(ROUTE);
    }

    @Test
    @DisplayName("a missing switch is created as a string with its default and its variants as fixed values")
    void missingSwitchIsCreatedWithItsDefaultAndFixedValues() {
        registrar.register(switches(new Switch(SWITCH, List.of("plain", "refund"), "refund")));

        Property<?> created = properties.readProperty(SWITCH);
        assertThat(created).isInstanceOf(PropertyString.class);
        assertThat(created.asString()).isEqualTo("refund");
        assertThat(fixedValues(created)).containsExactlyInAnyOrder("plain", "refund");
    }

    @Test
    @DisplayName("an existing flag is never changed: not its state, nor its group")
    void existingFlagIsNeverChanged() {
        features.create(new Feature(ROUTE, false, "set by a person", "elsewhere"));

        RegistrationResult result = registrar.register(routes(new Route(ROUTE, true)));

        Feature kept = features.read(ROUTE);
        assertThat(kept.isEnable()).isFalse();
        assertThat(kept.getGroup()).isEqualTo("elsewhere");
        assertThat(kept.getDescription()).isEqualTo("set by a person");
        assertThat(result).isEqualTo(new RegistrationResult(0, 0, 1));
    }

    @Test
    @DisplayName("an existing switch keeps its value, whatever the registration's default")
    void existingSwitchValueIsNeverChanged() {
        properties.createProperty(new PropertyString(SWITCH, "plain", Set.of("plain", "refund")));

        registrar.register(switches(new Switch(SWITCH, List.of("plain", "refund"), "refund")));

        assertThat(properties.readProperty(SWITCH).asString()).isEqualTo("plain");
    }

    @Test
    @DisplayName("a switch gains a new variant, its value untouched, and counts as unchanged")
    void switchGainsANewVariantItsValueUntouched() {
        properties.createProperty(new PropertyString(SWITCH, "plain", Set.of("plain", "refund")));

        RegistrationResult result = registrar.register(
                switches(new Switch(SWITCH, List.of("plain", "refund", "voucher"), "voucher")));

        Property<?> kept = properties.readProperty(SWITCH);
        assertThat(kept.asString()).isEqualTo("plain");
        assertThat(fixedValues(kept)).containsExactlyInAnyOrder("plain", "refund", "voucher");
        assertThat(result).isEqualTo(new RegistrationResult(0, 0, 1));
    }

    @Test
    @DisplayName("a variant the registration no longer names is kept")
    void variantsAreNeverRemoved() {
        properties.createProperty(new PropertyString(SWITCH, "refund", Set.of("plain", "refund")));

        registrar.register(switches(new Switch(SWITCH, List.of("plain"), "plain")));

        Property<?> kept = properties.readProperty(SWITCH);
        assertThat(kept.asString()).isEqualTo("refund");
        assertThat(fixedValues(kept)).containsExactlyInAnyOrder("plain", "refund");
    }

    @Test
    @DisplayName("new variants that would take the switch's stored fixed values over 1000 characters are 400, the switch untouched")
    void widenedVariantsOverTheColumnAreRefused() {
        // Stored as "a…, b…, c…, d…": 249 + 249 + 248 + 248 + 3 separators of 2 = 1000, the column full.
        Set<String> full = Set.of("a".repeat(249), "b".repeat(249), "c".repeat(248), "d".repeat(248));
        properties.createProperty(new PropertyString(SWITCH, "a".repeat(249), full));

        assertThatThrownBy(() -> registrar.register(switches(new Switch(SWITCH, List.of("e"), "e"))))
                .isInstanceOfSatisfying(AppException.class, refused -> {
                    assertThat(refused.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                    assertThat(refused.getDetails())
                            .isEqualTo("switches[0].variants: longer than 1000 characters as stored with the switch's own");
                });
        assertThat(fixedValues(properties.readProperty(SWITCH))).containsExactlyInAnyOrderElementsOf(full);
    }

    @Test
    @DisplayName("release rule: a released route switches on a flag a registration created off that no person touched")
    void releaseRuleSwitchesOnAnUntouchedRegistrationCreatedFlag() {
        features.create(new Feature(ROUTE, false, null, SERVICE));
        when(audit.createdOffByRegistration(ROUTE)).thenReturn(true);
        when(audit.changedByUserSinceCreated(ROUTE)).thenReturn(false);

        RegistrationResult result = registrar.register(routes(new Route(ROUTE, true)));

        assertThat(features.read(ROUTE).isEnable()).isTrue();
        assertThat(result).isEqualTo(new RegistrationResult(0, 1, 0));
    }

    @Test
    @DisplayName("release rule: a flag a person changed since it was created stays as the person left it")
    void releaseRuleLeavesAFlagAPersonChanged() {
        features.create(new Feature(ROUTE, false, null, SERVICE));
        when(audit.createdOffByRegistration(ROUTE)).thenReturn(true);
        when(audit.changedByUserSinceCreated(ROUTE)).thenReturn(true);

        RegistrationResult result = registrar.register(routes(new Route(ROUTE, true)));

        assertThat(features.read(ROUTE).isEnable()).isFalse();
        assertThat(result).isEqualTo(new RegistrationResult(0, 0, 1));
    }

    @Test
    @DisplayName("release rule: a flag a person created off is never released by a registration")
    void releaseRuleLeavesAFlagAPersonCreated() {
        features.create(new Feature(ROUTE, false, null, SERVICE));
        when(audit.createdOffByRegistration(ROUTE)).thenReturn(false);

        registrar.register(routes(new Route(ROUTE, true)));

        assertThat(features.read(ROUTE).isEnable()).isFalse();
    }

    @Test
    @DisplayName("release rule: a person's change before the flag was created again does not hold it back")
    void releaseRuleIgnoresChangesBeforeTheFlagWasRecreated() {
        // The trail holds a person's row from before the latest CREATE (the flag was deleted and a
        // registration created it again, off): changedByUserSinceCreated counts only rows after it.
        features.create(new Feature(ROUTE, false, null, SERVICE));
        when(audit.createdOffByRegistration(ROUTE)).thenReturn(true);
        when(audit.changedByUserSinceCreated(ROUTE)).thenReturn(false);

        RegistrationResult result = registrar.register(routes(new Route(ROUTE, true)));

        assertThat(features.read(ROUTE).isEnable()).isTrue();
        assertThat(result.released()).isEqualTo(1);
    }

    @Test
    @DisplayName("release rule: an unreleased route, or one already on, is left alone and the trail never read")
    void releaseRuleNeedsAReleasedRouteThatIsOff() {
        features.create(new Feature(ROUTE, false, null, SERVICE));
        features.create(new Feature(ROUTE + "/on", true, null, SERVICE));

        registrar.register(routes(new Route(ROUTE, false), new Route(ROUTE + "/on", true)));

        assertThat(features.read(ROUTE).isEnable()).isFalse();
        verify(audit, never()).createdOffByRegistration(anyString());
        verify(audit, never()).changedByUserSinceCreated(anyString());
    }

    @Test
    @DisplayName("every registered uid is touched, created or not, with its kind and release state")
    void everyRegisteredUidIsTouched() {
        features.create(new Feature(ROUTE, true, null, SERVICE));

        registrar.register(new RegistrationRequest(SERVICE,
                List.of(new Route(ROUTE, true), new Route(ROUTE + "/new", false)),
                List.of(new Switch(SWITCH, List.of("plain"), "plain"))));

        verify(registered).touch(ROUTE, Kind.ROUTE, SERVICE, true, NOW);
        verify(registered).touch(ROUTE + "/new", Kind.ROUTE, SERVICE, false, NOW);
        verify(registered).touch(SWITCH, Kind.SWITCH, SERVICE, null, NOW);
    }

    @Test
    @DisplayName("the answer counts what was created, released and left unchanged")
    void answerCountsCreatedReleasedUnchanged() {
        features.create(new Feature(ROUTE + "/held", false, null, SERVICE));
        features.create(new Feature(ROUTE + "/kept", true, null, SERVICE));
        properties.createProperty(new PropertyString(SWITCH, "plain", Set.of("plain")));
        when(audit.createdOffByRegistration(ROUTE + "/held")).thenReturn(true);

        RegistrationResult result = registrar.register(new RegistrationRequest(SERVICE,
                List.of(new Route(ROUTE + "/new", true), new Route(ROUTE + "/held", true), new Route(ROUTE + "/kept", true)),
                List.of(new Switch(SWITCH, List.of("plain"), "plain"),
                        new Switch(SWITCH + "-new", List.of("a", "b"), "a"))));

        assertThat(result).isEqualTo(new RegistrationResult(2, 1, 2));
    }

    @Test
    @DisplayName("registrations of one service take that service's lock first")
    void registrationTakesTheServiceLock() {
        registrar.register(routes(new Route(ROUTE, true)));

        verify(jdbc).sql("SELECT pg_advisory_xact_lock(hashtext(:service))");
        verify(jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:service))")).param("service", SERVICE);
    }
}
