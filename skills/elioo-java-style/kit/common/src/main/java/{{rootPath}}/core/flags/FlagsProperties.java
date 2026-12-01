package {{root}}.core.flags;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import org.ff4j.core.Feature;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.flags.*} (P41), set in {@code application.properties} from the environment. With
 * {@code enabled=false} (the default there) the service needs no ff4j server: no refresher runs,
 * only {@code local} flags apply, every released route is on and every switch uses its default.
 *
 * @param enabled         whether the refresher fetches flags from the ff4j server
 * @param server          the ff4j server; its base URL is required when {@code enabled}
 * @param refreshInterval how often the refresher fetches (never on a request thread)
 * @param local           flags for local runs, name to value ({@code true}/{@code false} for a
 *                        feature, any string for a switch)
 */
@ConfigurationProperties("elioo.flags")
@Validated
public record FlagsProperties(boolean enabled, @Valid Server server, @NotNull Duration refreshInterval,
        Map<String, String> local) {

    public FlagsProperties {
        if (enabled && (server == null || server.baseUrl() == null)) {
            throw new IllegalArgumentException(
                    "elioo.flags.server.base-url is required when elioo.flags.enabled=true");
        }
        requireAtLeastOneMilli("elioo.flags.refresh-interval", refreshInterval);
        local = local == null ? Map.of() : Map.copyOf(local);
    }

    /**
     * The {@link #local} flags as one snapshot, loaded once when the refresher is off: a value of
     * {@code true} or {@code false} (any case) is a feature, any other value a property (a switch).
     * Spring keeps the dots of a key; a key with other characters needs brackets, as every route
     * flag does: {@code elioo.flags.local.[route.GET./api/v1/meds/patient/readings]=false}.
     */
    public FlagDocument localFlags() {
        Map<String, Feature> features = new LinkedHashMap<>();
        Map<String, String> properties = new LinkedHashMap<>();
        local.forEach((name, value) -> {
            String trimmed = value == null ? "" : value.strip();
            if ("true".equalsIgnoreCase(trimmed) || "false".equalsIgnoreCase(trimmed)) {
                features.put(name, new Feature(name, Boolean.parseBoolean(trimmed)));
            } else {
                properties.put(name, value);
            }
        });
        return new FlagDocument(features, properties);
    }

    /**
     * The ff4j server (its REST API, {@code ff4j-webapi}).
     *
     * @param baseUrl         the API's base URL; blank is none
     * @param token           sent as {@code Authorization: Bearer <token>} when set; blank is none.
     *                        Never shown by {@link #toString()}
     * @param connectTimeout  how long a connection may take to open
     * @param responseTimeout the longest the server may stay silent
     */
    public record Server(String baseUrl, String token, @NotNull Duration connectTimeout,
            @NotNull Duration responseTimeout) {

        public Server {
            baseUrl = baseUrl == null || baseUrl.isBlank() ? null : baseUrl.strip();
            token = token == null || token.isBlank() ? null : token.strip();
            // Netty takes whole milliseconds and reads 0 as no timeout at all.
            requireAtLeastOneMilli("elioo.flags.server.connect-timeout", connectTimeout);
            requireAtLeastOneMilli("elioo.flags.server.response-timeout", responseTimeout);
        }

        @Override
        public String toString() {
            return "Server[baseUrl=" + baseUrl + ", token=" + (token == null ? "none" : "***")
                    + ", connectTimeout=" + connectTimeout + ", responseTimeout=" + responseTimeout + "]";
        }
    }

    private static void requireAtLeastOneMilli(String property, Duration value) {
        if (value != null && value.toMillis() < 1) {
            throw new IllegalArgumentException(property + " must be at least 1ms, was " + value);
        }
    }
}
