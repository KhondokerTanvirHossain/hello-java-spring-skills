package {{root}}.core.config;

import java.time.Duration;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.http-client.*} (GUIDE §9 pool rule): the outbound HTTP pool, set on purpose in
 * {@code application.properties} from the environment. None has a default here: a missing one stops
 * the service at startup ({@link PoolSettingsCheck}).
 *
 * @param maxConnections         connections per downstream host (Reactor Netty keeps one pool per host)
 * @param pendingAcquireMaxCount calls that may queue for a connection; one more fails at once, 0 queues none
 * @param connectTimeout         how long a connection may take to open, and how long a queued call
 *                               waits for one
 * @param responseTimeout        how long a downstream may take to answer
 */
@ConfigurationProperties("elioo.http-client")
@Validated
public record HttpClientProperties(
        @NotNull @Positive Integer maxConnections,
        @NotNull @PositiveOrZero Integer pendingAcquireMaxCount,
        @NotNull Duration connectTimeout,
        @NotNull Duration responseTimeout) {

    public HttpClientProperties {
        // Netty reads a connect timeout of 0 as none at all: the call would wait forever.
        requirePositive("elioo.http-client.connect-timeout", connectTimeout);
        requirePositive("elioo.http-client.response-timeout", responseTimeout);
    }

    private static void requirePositive(String property, Duration value) {
        if (value != null && (value.isNegative() || value.isZero())) {
            throw new IllegalArgumentException(property + " must be positive, was " + value);
        }
    }
}
