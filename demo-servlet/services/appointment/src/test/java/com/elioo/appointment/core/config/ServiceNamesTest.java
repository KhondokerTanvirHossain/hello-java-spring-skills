package com.elioo.appointment.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A service may not be named {@code platform} or {@code tenant} (P51): the platform's topics and the tenant flag
 * overrides start with those names. Any other name, a hyphenated one or one that only starts with them, is a service's.
 */
@DisplayName("ServiceNames")
class ServiceNamesTest {

    @Test
    @DisplayName("platform and tenant are refused, naming the setting")
    void reservedNamesAreRefused() {
        for (String reserved : new String[] {"platform", "tenant"}) {
            assertThat(ServiceNames.isReserved(reserved)).as(reserved).isTrue();
            assertThatThrownBy(() -> ServiceNames.requireUsable(reserved)).as(reserved)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("spring.application.name must not be platform or tenant");
        }
    }

    @Test
    @DisplayName("any other name is usable: a hyphenated one, or one that only starts with a reserved name")
    void otherNamesAreUsable() {
        for (String service : new String[] {"meds", "health-record", "platforms", "tenant-registry", "platform-x"}) {
            assertThat(ServiceNames.isReserved(service)).as(service).isFalse();
            assertThat(ServiceNames.requireUsable(service)).isEqualTo(service);
        }
        assertThat(ServiceNames.isReserved(null)).isFalse();
    }
}
