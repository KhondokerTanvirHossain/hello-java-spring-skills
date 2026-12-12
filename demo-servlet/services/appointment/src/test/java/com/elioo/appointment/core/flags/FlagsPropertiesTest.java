package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** {@code elioo.flags.*} (P41): a service runs without an ff4j server, and with one it needs its URL. */
@DisplayName("FlagsProperties")
class FlagsPropertiesTest {

    private static final Duration SECOND = Duration.ofSeconds(1);

    private static FlagsProperties.Server server(String baseUrl, String token) {
        return new FlagsProperties.Server(baseUrl, token, SECOND, SECOND);
    }

    @Test
    @DisplayName("enabled with a blank or missing base URL refuses startup")
    void enabledNeedsBaseUrl() {
        assertThatThrownBy(() -> new FlagsProperties(true, server(" ", null), Duration.ofSeconds(10), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags.server.base-url");
        assertThatThrownBy(() -> new FlagsProperties(true, null, Duration.ofSeconds(10), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("disabled needs no server; no local flags is an empty map")
    void disabledNeedsNoServer() {
        FlagsProperties properties = new FlagsProperties(false, null, Duration.ofSeconds(10), null);

        assertThat(properties.enabled()).isFalse();
        assertThat(properties.local()).isEmpty();
    }

    @Test
    @DisplayName("a blank token is no token; toString never shows a token")
    void tokenIsOptionalAndHidden() {
        assertThat(server("http://ff4j:8080", " ").token()).isNull();
        assertThat(server("http://ff4j:8080", "s3cret").toString()).doesNotContain("s3cret");
    }

    @Test
    @DisplayName("a refresh interval or timeout under one millisecond is refused")
    void durationsArePositive() {
        assertThatThrownBy(() -> new FlagsProperties(false, null, Duration.ZERO, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags.refresh-interval");
        assertThatThrownBy(() -> new FlagsProperties.Server("http://ff4j:8080", null, Duration.ZERO, SECOND))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags.server.connect-timeout");
    }

    @Test
    @DisplayName("the registration interval is 24 hours for the four-argument constructor")
    void registrationIntervalDefaultsTo24h() {
        assertThat(new FlagsProperties(false, null, Duration.ofSeconds(10), Map.of()).registrationInterval())
                .isEqualTo(Duration.ofHours(24));
        assertThat(new FlagsProperties.Server("http://ff4j:8080", null, SECOND, SECOND).registerToken()).isNull();
    }

    @Test
    @DisplayName("a registration interval under one millisecond is refused")
    void registrationIntervalBelowOneMilliRefused() {
        assertThatThrownBy(() -> new FlagsProperties(false, null, Duration.ofSeconds(10), Duration.ZERO, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags.registration-interval");
    }

    @Test
    @DisplayName("a local tenant override (tenant.<slug>.<feature>=true|false) is a property, not a feature")
    void localTenantOverrideIsAProperty() {
        MapConfigurationPropertySource source = new MapConfigurationPropertySource(Map.of(
                "elioo.flags.refresh-interval", "10s",
                "elioo.flags.local.[tenant.beta.meds.rounding]", "false",
                "elioo.flags.local.[meds.rounding]", "true"));
        FlagDocument local = new Binder(source).bind("elioo.flags", FlagsProperties.class).get().localFlags();

        assertThat(local.properties()).containsEntry("tenant.beta.meds.rounding", "false");
        assertThat(local.features()).containsOnlyKeys("meds.rounding");
    }

    @Test
    @DisplayName("a blank register token is none; toString never shows it")
    void registerTokenNeverInToString() {
        FlagsProperties.Server withToken = new FlagsProperties.Server("http://ff4j:8080", null, SECOND, SECOND,
                " r3gister ");

        assertThat(withToken.registerToken()).isEqualTo("r3gister");
        assertThat(withToken.toString()).doesNotContain("r3gister").contains("registerToken=***");
        assertThat(new FlagsProperties.Server("http://ff4j:8080", null, SECOND, SECOND, " ").registerToken()).isNull();
    }
}
