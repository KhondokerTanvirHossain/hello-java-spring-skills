package {{root}}.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
}
