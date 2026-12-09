package com.elioo.tenants.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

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

    /** The moves the lifecycle allows (T§5.5, T§5.6): everything else is refused. */
    private static final java.util.Map<TenantStatus, Set<TenantStatus>> ALLOWED = java.util.Map.of(
            TenantStatus.PROVISIONING, Set.of(TenantStatus.ACTIVE, TenantStatus.OFFBOARDING),
            TenantStatus.ACTIVE, Set.of(TenantStatus.SUSPENDED, TenantStatus.OFFBOARDING),
            TenantStatus.SUSPENDED, Set.of(TenantStatus.ACTIVE, TenantStatus.OFFBOARDING),
            TenantStatus.OFFBOARDING, Set.of(TenantStatus.REMOVED),
            TenantStatus.REMOVED, Set.of());

    private static Stream<Arguments> allowedPairs() {
        return ALLOWED.entrySet().stream().flatMap(e -> e.getValue().stream().map(next -> Arguments.of(e.getKey(), next)));
    }

    private static Stream<Arguments> refusedPairs() {
        return Stream.of(TenantStatus.values()).flatMap(from -> Stream.of(TenantStatus.values())
                .filter(next -> !ALLOWED.get(from).contains(next)).map(next -> Arguments.of(from, next)));
    }

    @ParameterizedTest(name = "{0} to {1}")
    @MethodSource("allowedPairs")
    @DisplayName("allowedMoves: these moves are allowed")
    void allowedMoves(TenantStatus from, TenantStatus next) {
        assertThat(from.canMoveTo(next)).isTrue();
    }

    @ParameterizedTest(name = "{0} to {1}")
    @MethodSource("refusedPairs")
    @DisplayName("everythingElseRefused: the other pairs, itself included, are refused")
    void everythingElseRefused(TenantStatus from, TenantStatus next) {
        assertThat(from.canMoveTo(next)).isFalse();
    }

    @Test
    @DisplayName("the allowed and the refused pairs are the 25 pairs of five statuses")
    void allTwentyFivePairsAreCovered() {
        assertThat(allowedPairs().count() + refusedPairs().count()).isEqualTo(25);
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
    @DisplayName("an audit retention over 100 years is refused, however it is written")
    void auditRetentionOver100YearsRefused() {
        assertThat(AuditRetention.parse("P100Y").json()).isEqualTo("P100Y");
        assertThat(AuditRetention.parse("P1200M").json()).isEqualTo("P1200M");
        for (String tooLong : new String[] {"P101Y", "P100Y1D", "P1201M", "P36600D", "P999999999Y", "P99999999999999999999D"}) {
            assertThatThrownBy(() -> AuditRetention.parse(tooLong)).as(tooLong).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> AuditRetention.parse("P101Y")).hasMessage(AuditRetention.TOO_LONG);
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
