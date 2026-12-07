package com.elioo.appointment.core.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.zip.CRC32;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.messaging.*} (spec §5.3), set in {@code messaging.properties} from the environment.
 * With {@code enabled=false} (the default there) nothing talks to Kafka: no relay round and no
 * listener starts, and the outbox still fills, so a local run without Kafka loses nothing.
 *
 * @param enabled     whether the relay and the listeners run
 * @param outboxTable {@code <schema>.outbox_event}
 * @param relay       the relay's schedule and limits
 * @param republish   a topic to write every live entity of to the outbox, then exit; blank is none
 */
@ConfigurationProperties("elioo.messaging")
@Validated
public record MessagingProperties(
        boolean enabled,
        @NotBlank @Pattern(regexp = "^[a-z_][a-z0-9_]*\\.outbox_event$") String outboxTable,
        @Valid @NotNull @DefaultValue Relay relay,
        String republish) {

    private static final String LOCK_PREFIX = "elioo.outbox.";

    /**
     * The relay's advisory lock id: {@code relay.lock-id} when set, else the CRC32 of
     * {@code elioo.outbox.<service>}, the same on every instance of one service and different
     * between services sharing a database.
     */
    public long lockId(String serviceName) {
        if (relay.lockId() != null) {
            return relay.lockId();
        }
        CRC32 crc = new CRC32();
        crc.update((LOCK_PREFIX + serviceName).getBytes(StandardCharsets.UTF_8));
        return crc.getValue();
    }

    /** Whether this run republishes a topic instead of serving. */
    public boolean republishing() {
        return republish != null && !republish.isBlank();
    }

    /**
     * {@code elioo.messaging.relay.*}. The defaults hold when a property is absent.
     *
     * @param enabled              false in a consume-only service, which has no outbox table
     * @param interval             the pause between rounds, at least 50 ms
     * @param batchSize            the most rows one round reads and sends
     * @param lockId               the advisory lock id; null derives it from the service name
     * @param retention            how long a published row is kept
     * @param housekeepingInterval how often published rows past {@code retention} are deleted
     */
    public record Relay(
            @DefaultValue("true") boolean enabled,
            @NotNull @DefaultValue("200ms") Duration interval,
            @Min(1) @Max(5000) @DefaultValue("500") int batchSize,
            Long lockId,
            @NotNull @DefaultValue("7d") Duration retention,
            @NotNull @DefaultValue("1h") Duration housekeepingInterval) {

        private static final Duration MIN_INTERVAL = Duration.ofMillis(50);

        public Relay {
            if (interval != null && interval.compareTo(MIN_INTERVAL) < 0) {
                throw new IllegalArgumentException(
                        "elioo.messaging.relay.interval must be at least 50ms, was " + interval);
            }
        }
    }
}
