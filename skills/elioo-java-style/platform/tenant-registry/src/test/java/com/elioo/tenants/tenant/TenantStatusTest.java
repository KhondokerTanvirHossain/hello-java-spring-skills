package com.elioo.tenants.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TenantStatus, TenantMode, AuditRetention and OffboardingPolicy")
class TenantStatusTest {

    @Test
    @DisplayName("a status moves only along the lifecycle")
    void statusMoves() {
        assertThat(TenantStatus.PROVISIONING.canMoveTo(TenantStatus.ACTIVE)).isTrue();
        assertThat(TenantStatus.PROVISIONING.canMoveTo(TenantStatus.OFFBOARDING)).isTrue();
        assertThat(TenantStatus.PROVISIONING.canMoveTo(TenantStatus.SUSPENDED)).isFalse();
        assertThat(TenantStatus.ACTIVE.canMoveTo(TenantStatus.SUSPENDED)).isTrue();
        assertThat(TenantStatus.ACTIVE.canMoveTo(TenantStatus.OFFBOARDING)).isTrue();
        assertThat(TenantStatus.ACTIVE.canMoveTo(TenantStatus.PROVISIONING)).isFalse();
        assertThat(TenantStatus.SUSPENDED.canMoveTo(TenantStatus.ACTIVE)).isTrue();
        assertThat(TenantStatus.SUSPENDED.canMoveTo(TenantStatus.OFFBOARDING)).isTrue();
        assertThat(TenantStatus.OFFBOARDING.canMoveTo(TenantStatus.REMOVED)).isTrue();
        assertThat(TenantStatus.OFFBOARDING.canMoveTo(TenantStatus.ACTIVE)).isFalse();
        for (TenantStatus next : TenantStatus.values()) {
            assertThat(TenantStatus.REMOVED.canMoveTo(next)).as("removed to " + next).isFalse();
        }
        assertThat(TenantStatus.OFFBOARDING.json()).isEqualTo("offboarding");
        assertThat(TenantStatus.of("suspended")).isEqualTo(TenantStatus.SUSPENDED);
    }

    @Test
    @DisplayName("a mode is read and written as its contract name")
    void modeNames() {
        assertThat(TenantMode.API_CLIENT.json()).isEqualTo("api-client");
        assertThat(TenantMode.of("organization")).isEqualTo(TenantMode.ORGANIZATION);
        assertThatThrownBy(() -> TenantMode.of("Realm")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the audit retention is with-data or a period, counted from removal")
    void auditRetention() {
        assertThat(AuditRetention.parse("with-data").withData()).isTrue();
        assertThat(AuditRetention.parse("with-data").json()).isEqualTo("with-data");
        assertThat(AuditRetention.parse("P2Y").withData()).isFalse();
        assertThat(AuditRetention.parse("P2Y").json()).isEqualTo("P2Y");
        assertThat(AuditRetention.parse("P1Y6M10D").json()).isEqualTo("P1Y6M10D");
        for (String bad : new String[] {null, "", "P", "p2y", "P1W", "-P1Y", "2Y", "with data"}) {
            assertThatThrownBy(() -> AuditRetention.parse(bad)).as(String.valueOf(bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("removal is due after the larger of the grace period and the retention")
    void removalDue() {
        java.time.Instant start = java.time.Instant.parse("2026-12-08T00:00:00Z");
        OffboardingPolicy defaults = OffboardingPolicy.defaults();
        assertThat(defaults).isEqualTo(new OffboardingPolicy(true, 90, 0, AuditRetention.parse("with-data")));
        assertThat(defaults.removalDue(start)).isEqualTo(start.plus(java.time.Duration.ofDays(90)));
        assertThat(new OffboardingPolicy(true, 10, 400, AuditRetention.parse("with-data")).removalDue(start))
                .isEqualTo(start.plus(java.time.Duration.ofDays(400)));
    }
}
