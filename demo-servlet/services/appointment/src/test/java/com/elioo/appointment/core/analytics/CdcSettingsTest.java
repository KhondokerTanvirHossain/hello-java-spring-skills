package com.elioo.appointment.core.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@code elioo.analytics.*} (P52): the CDC login's password never reaches a log line through the record's text (D17, P32). */
@DisplayName("CdcSettings")
class CdcSettingsTest {

    @Test
    @DisplayName("toString hides the secret")
    void toStringHidesTheSecret() {
        CdcSettings settings = new CdcSettings(true, "appointment", "appointment", "main", "s3cr3t-value", "attribute");

        assertThat(settings.toString()).doesNotContain("s3cr3t-value").contains("cdcPassword=***")
                .contains("service=appointment");
    }

    @Test
    @DisplayName("toString shows none for a blank password")
    void toStringShowsNoneWhenBlank() {
        CdcSettings settings = new CdcSettings(false, "appointment", "appointment", "main", "", "attribute");

        assertThat(settings.toString()).contains("cdcPassword=none");
    }
}
