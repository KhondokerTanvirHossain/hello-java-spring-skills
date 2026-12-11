package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class TenantDirectoryTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final TenantDirectory directory = new TenantDirectory(meters);

    private static byte[] json(String id, String status, String realm, String org, List<String> clients,
            List<String> hosts) {
        return ("{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"modes\":[\"realm\"],\"identity\":{\"realm\":"
                + quote(realm) + ",\"organizationId\":" + quote(org) + ",\"clientIds\":" + array(clients)
                + "},\"hosts\":" + array(hosts) + ",\"updatedAt\":\"2026-12-08T09:30:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String quote(String s) {
        return s == null ? "null" : "\"" + s + "\"";
    }

    private static String array(List<String> items) {
        return items.stream().map(TenantDirectoryTest::quote).collect(Collectors.joining(",", "[", "]"));
    }

    private void put(String id, String status, String realm) {
        directory.apply(id, json(id, status, realm, null, List.of(), List.of()));
    }

    @Test
    void indexesEveryIdentity() {
        directory.apply("acme", json("acme", "active", "t-acme", "org-1", List.of("c-1", "c-2"),
                List.of("acme.localhost")));

        assertThat(directory.bySlug("acme")).isPresent();
        assertThat(directory.byRealm("t-acme")).map(TenantRecord::id).contains("acme");
        assertThat(directory.byOrganization("org-1")).map(TenantRecord::id).contains("acme");
        assertThat(directory.byClient("c-2")).map(TenantRecord::id).contains("acme");
        assertThat(directory.byHost("acme.localhost")).map(TenantRecord::id).contains("acme");
        assertThat(directory.byRealm("nope")).isEmpty();
        assertThat(directory.byRealm(null)).isEmpty();
        assertThat(directory.size()).isEqualTo(1);
    }

    @Test
    void tombstoneForgets() {
        put("acme", "active", "t-acme");
        directory.apply("acme", null);

        assertThat(directory.bySlug("acme")).isEmpty();
        assertThat(directory.byRealm("t-acme")).isEmpty();
        assertThat(directory.size()).isZero();
    }

    @Test
    void laterRecordReplacesEarlier() {
        put("acme", "active", "t-acme");
        put("acme", "suspended", "t-acme-2");

        assertThat(directory.byRealm("t-acme")).isEmpty();
        assertThat(directory.byRealm("t-acme-2")).map(TenantRecord::status).contains(TenantStatus.SUSPENDED);
        assertThat(directory.size()).isEqualTo(1);
    }

    @Test
    void identityClaimedTwiceResolvesToNobody() {
        put("acme", "active", "shared-x");
        put("beta", "active", "shared-x");

        assertThat(directory.byRealm("shared-x")).isEmpty();
        assertThat(directory.bySlug("acme")).isPresent();
        assertThat(directory.bySlug("beta")).isPresent();
        assertThat(meters.counter("gateway.tenant.conflicts", "kind", "realm").count()).isEqualTo(1.0);

        put("acme", "active", "t-acme");

        assertThat(directory.byRealm("shared-x")).map(TenantRecord::id).contains("beta");
        assertThat(directory.byRealm("t-acme")).map(TenantRecord::id).contains("acme");
    }

    @Test
    void aConflictIsCountedOnceNotOnEveryLaterMessage() {
        put("acme", "active", "shared-x");
        put("beta", "active", "shared-x");
        put("gamma", "active", "g");
        put("delta", "active", "d");

        assertThat(meters.counter("gateway.tenant.conflicts", "kind", "realm").count()).isEqualTo(1.0);
    }

    @Test
    void everyIdentityKindCanConflict() {
        directory.apply("acme", json("acme", "active", null, "o", List.of("c"), List.of("h.test")));
        directory.apply("beta", json("beta", "active", null, "o", List.of("c"), List.of("h.test")));

        assertThat(directory.byOrganization("o")).isEmpty();
        assertThat(directory.byClient("c")).isEmpty();
        assertThat(directory.byHost("h.test")).isEmpty();
    }

    @Test
    void hostMatchIgnoresCase() {
        directory.apply("acme", json("acme", "active", "t-acme", null, List.of(), List.of("acme.localhost")));

        assertThat(directory.byHost("ACME.localhost")).map(TenantRecord::id).contains("acme");
        assertThat(directory.byHost("acme.localhost:58080")).isEmpty();
    }

    @Test
    void removedIsOnlyBySlug() {
        directory.apply("acme", json("acme", "removed", "t-acme", "o", List.of("c"), List.of("acme.localhost")));

        assertThat(directory.bySlug("acme")).map(TenantRecord::status).contains(TenantStatus.REMOVED);
        assertThat(directory.byRealm("t-acme")).isEmpty();
        assertThat(directory.byOrganization("o")).isEmpty();
        assertThat(directory.byClient("c")).isEmpty();
        assertThat(directory.byHost("acme.localhost")).isEmpty();
    }

    @Test
    void invalidValueKeepsPrevious() {
        put("acme", "active", "t-acme");
        directory.apply("acme", "{\"id\":\"acme\",\"status\":\"paused\"}".getBytes(StandardCharsets.UTF_8));
        directory.apply("beta", "garbage".getBytes(StandardCharsets.UTF_8));

        assertThat(directory.byRealm("t-acme")).map(TenantRecord::status).contains(TenantStatus.ACTIVE);
        assertThat(directory.bySlug("beta")).isEmpty();
        assertThat(meters.counter("gateway.tenant.records.invalid").count()).isEqualTo(2.0);
    }

    @Test
    void knownRealmExcludesRemoved() {
        put("acme", "active", "t-acme");
        put("beta", "removed", "t-beta");
        put("gamma", "suspended", "t-gamma");

        assertThat(directory.knownRealm("t-acme")).isTrue();
        assertThat(directory.knownRealm("t-gamma")).isTrue();
        assertThat(directory.knownRealm("t-beta")).isFalse();
        assertThat(directory.knownRealm("t-other")).isFalse();
    }

    @Test
    void nullLookupsAreEmptyNotAnError() {
        assertThat(directory.bySlug(null)).isEmpty();
        assertThat(directory.byHost(null)).isEmpty();
        put("acme", "active", "t-acme");

        assertThat(directory.bySlug(null)).isEmpty();
        assertThat(directory.byRealm(null)).isEmpty();
        assertThat(directory.byOrganization(null)).isEmpty();
        assertThat(directory.byClient(null)).isEmpty();
        assertThat(directory.byHost(null)).isEmpty();
        assertThat(directory.knownRealm(null)).isFalse();
    }

    @Test
    void twoSharedHostsBetweenTheSamePairAreTwoConflicts() {
        directory.apply("acme", json("acme", "active", null, null, List.of(), List.of("a.test", "b.test")));
        directory.apply("beta", json("beta", "active", null, null, List.of(), List.of("a.test", "b.test")));

        assertThat(meters.counter("gateway.tenant.conflicts", "kind", "host").count()).isEqualTo(2.0);
    }

    @Test
    void aSecondSharedHostLaterIsCountedToo() {
        directory.apply("acme", json("acme", "active", null, null, List.of(), List.of("a.test", "b.test")));
        directory.apply("beta", json("beta", "active", null, null, List.of(), List.of("a.test")));
        assertThat(meters.counter("gateway.tenant.conflicts", "kind", "host").count()).isEqualTo(1.0);

        directory.apply("beta", json("beta", "active", null, null, List.of(), List.of("a.test", "b.test")));

        assertThat(meters.counter("gateway.tenant.conflicts", "kind", "host").count()).isEqualTo(2.0);
        assertThat(directory.byHost("a.test")).isEmpty();
        assertThat(directory.byHost("b.test")).isEmpty();
    }

    @Test
    void caughtUpOnlyAfterMarked() {
        assertThat(directory.caughtUp()).isFalse();
        directory.markCaughtUp();
        assertThat(directory.caughtUp()).isTrue();
    }

    @Test
    void removedOrganizationIsOnlyARemovedTenantsOwn() {
        directory.apply("beta", json("beta", "removed", null, "org-b", List.of(), List.of()));
        directory.apply("gamma", json("gamma", "active", null, "org-g", List.of(), List.of()));

        assertThat(directory.removedOrganization("org-b")).isTrue();
        assertThat(directory.removedOrganization("org-g")).isFalse();
        assertThat(directory.removedOrganization("org-unknown")).isFalse();
        assertThat(directory.removedOrganization(null)).isFalse();

        // Held again by a tenant that is not removed: no longer refused up front.
        directory.apply("delta", json("delta", "active", null, "org-b", List.of(), List.of()));
        assertThat(directory.removedOrganization("org-b")).isFalse();
    }
}
