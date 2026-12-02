package com.elioo.sample.vitalsign.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.sample.core.flags.FeatureSwitches;
import com.elioo.sample.vitalsign.application.port.out.ReadingRounding;
import com.elioo.sample.vitalsign.application.service.FloorReadingRounding;
import com.elioo.sample.vitalsign.application.service.HalfUpReadingRounding;

import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.providers.memory.Flag;
import dev.openfeature.sdk.providers.memory.InMemoryProvider;

/**
 * The reading-rounding switch on its own (GUIDE §15): the switch bean over OpenFeature's in-memory
 * provider, one test per variant and one for the default.
 */
@DisplayName("VitalSignSwitchConfig: the reading.rounding switch")
class VitalSignSwitchConfigTest {

    private static final String SERVICE = "meds";
    private static final String FLAG = "meds.reading.rounding";
    private static final BigDecimal READING = new BigDecimal("72.45");

    private final OpenFeatureAPI api = OpenFeatureAPI.createIsolated();

    @AfterEach
    void release() {
        api.shutdown();
    }

    /** The switch with the given flags in OpenFeature's in-memory provider. */
    private ReadingRounding rounding(Map<String, Flag<?>> flags) {
        api.setProviderAndWait(SERVICE, new InMemoryProvider(flags));
        FeatureSwitches switches = new FeatureSwitches(api.getClient(SERVICE), SERVICE);
        return new VitalSignSwitchConfig().readingRounding(switches, new HalfUpReadingRounding(),
                new FloorReadingRounding());
    }

    private static Map<String, Flag<?>> flag(String variant) {
        return Map.of(FLAG, Flag.<String>builder().variant("value", variant).defaultVariant("value").build());
    }

    @Test
    @DisplayName("no flag: the default variant, half-up")
    void noFlagIsHalfUp() {
        assertThat(rounding(Map.of()).round(READING)).isEqualByComparingTo("72.5");
    }

    @Test
    @DisplayName("meds.reading.rounding=floor: the floor variant")
    void floorFlagIsFloor() {
        assertThat(rounding(flag("floor")).round(READING)).isEqualByComparingTo("72.4");
    }

    @Test
    @DisplayName("meds.reading.rounding=half-up: the half-up variant")
    void halfUpFlagIsHalfUp() {
        assertThat(rounding(flag("half-up")).round(READING)).isEqualByComparingTo("72.5");
    }

    @Test
    @DisplayName("a value that names no variant: the default, half-up")
    void unknownValueIsHalfUp() {
        assertThat(rounding(flag("ceiling")).round(READING)).isEqualByComparingTo("72.5");
    }
}
