package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link FlagDocument#forService}, the refresher's filter (P41, P51 R11): of the shared property
 * store it keeps the service's own switches and the tenant overrides of the service's own features.
 */
@DisplayName("FlagDocument.forService")
class FlagDocumentTest {

    /** The group answer of a service named {@code meds}: one feature, {@code meds.rounding}. */
    private static final String GROUP = """
            [{"uid":"meds.rounding","enable":true,"description":null,"group":"meds","permissions":[],
              "flippingStrategy":null,"customProperties":{}}]
            """;

    private static String properties(String... nameValues) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < nameValues.length; i += 2) {
            json.append(i == 0 ? "" : ",").append("{\"name\":\"").append(nameValues[i])
                    .append("\",\"type\":\"org.ff4j.property.PropertyString\",\"value\":\"")
                    .append(nameValues[i + 1]).append("\",\"fixedValues\":[]}");
        }
        return json.append(']').toString();
    }

    @Test
    @DisplayName("keeps tenant.<slug>.<feature> when the feature is one of the service's")
    void forServiceKeepsTenantOverridesOfItsOwnFeatures() {
        FlagDocument document = FlagDocument.forService("meds", GROUP,
                properties("tenant.beta.meds.rounding", "false"));

        assertThat(document.properties()).containsEntry("tenant.beta.meds.rounding", "false");
        assertThat(document.features()).containsOnlyKeys("meds.rounding");
    }

    @Test
    @DisplayName("drops tenant.<slug>.<feature> when the feature is another service's")
    void forServiceDropsTenantOverridesOfOtherFeatures() {
        FlagDocument document = FlagDocument.forService("meds", GROUP,
                properties("tenant.beta.billing.export", "false", "tenant.beta.meds.rounding", "true"));

        assertThat(document.properties()).doesNotContainKey("tenant.beta.billing.export")
                .containsEntry("tenant.beta.meds.rounding", "true");
    }

    @Test
    @DisplayName("still keeps the service's own switches and drops another service's")
    void forServiceKeepsOwnSwitchesOnly() {
        FlagDocument document = FlagDocument.forService("meds", GROUP,
                properties("meds.page-size", "20", "billing.page-size", "50"));

        assertThat(document.properties()).containsOnlyKeys("meds.page-size");
    }
}
