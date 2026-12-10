package com.elioo.audit.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.audit.config.AuditServiceProperties.Tenancy;

/** {@code elioo.audit.tenancy.*}: off needs nothing; on needs the issuer base and the export destination. */
@DisplayName("AuditServiceProperties.Tenancy")
class TenancyPropertiesTest {

    @Test
    @DisplayName("off with nothing set is valid")
    void offNeedsNothing() {
        assertThat(new Tenancy(false, null, "t-", null).enabled()).isFalse();
    }

    @Test
    @DisplayName("on with both URIs is valid")
    void onWithBothUris() {
        assertThat(new Tenancy(true, "https://id.example/realms/", "t-", "file:/exports").enabled()).isTrue();
    }

    @Test
    @DisplayName("on without the issuer base, or without the export destination, refuses the start")
    void onNeedsBothUris() {
        assertThatThrownBy(() -> new Tenancy(true, "", "t-", "file:/exports")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Tenancy(true, "https://id.example/realms/", "t-", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
