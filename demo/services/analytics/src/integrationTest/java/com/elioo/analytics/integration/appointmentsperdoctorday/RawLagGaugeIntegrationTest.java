package com.elioo.analytics.integration.appointmentsperdoctorday;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.RawLagGauge;

import io.micrometer.core.instrument.MeterRegistry;

@DisplayName("Raw lag gauge")
class RawLagGaugeIntegrationTest extends AbstractAnalyticsIntegrationTest {

    @Autowired
    private RawLagGauge gauge;

    @Autowired
    private MeterRegistry meters;

    @Test
    @DisplayName("reads the heartbeat's age in seconds, tagged with the source and the database")
    void readsTheHeartbeatAge() {
        raw.heartbeat("main", Instant.now().minusSeconds(100));

        gauge.poll().block();

        double lag = meters.get("elioo.analytics.raw.lag").tag("source", "appointment").tag("database", "main")
                .gauge().value();
        assertThat(lag).isBetween(100.0, 160.0);
    }
}
