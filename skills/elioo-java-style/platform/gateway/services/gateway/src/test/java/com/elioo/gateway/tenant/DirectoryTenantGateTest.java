package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.util.unit.DataSize;

import com.elioo.gateway.auth.TokenClaims;
import com.elioo.gateway.auth.TokenVerdict;
import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.route.RouteTarget;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class DirectoryTenantGateTest {

    private static final String SHARED = "http://auth.localhost:58081/realms/shared";
    private static final String ACME_REALM = "http://auth.localhost:58081/realms/t-acme";
    private static final KeycloakEndpoints ENDPOINTS =
            KeycloakEndpoints.of(URI.create(SHARED), URI.create("http://keycloak:8080"));

    private static final RouteGroup REALM_GROUP =
            new RouteGroup("staff", TenantMode.REALM, false, true, List.of(), List.of("/api/**"));
    private static final RouteGroup CLIENT_GROUP =
            new RouteGroup("partner", TenantMode.API_CLIENT, false, false, List.of(), List.of("/partner/**"));
    private static final RouteGroup PLATFORM_GROUP =
            new RouteGroup("platform", null, true, false, List.of(), List.of("/platform/**"));

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final TenantDirectory directory = new TenantDirectory(meters);
    private final DirectoryTenantGate gate =
            new DirectoryTenantGate(new TenantResolver(directory, "shared", ENDPOINTS), meters);

    @BeforeEach
    void acme() {
        String json = "{\"id\":\"acme\",\"status\":\"active\",\"modes\":[\"realm\",\"api-client\"],"
                + "\"identity\":{\"realm\":\"t-acme\",\"organizationId\":null,\"clientIds\":[\"api-acme\"]},"
                + "\"hosts\":[],\"updatedAt\":\"2026-12-08T09:30:00Z\"}";
        directory.apply("acme", json.getBytes(StandardCharsets.UTF_8));
        directory.markCaughtUp();
    }

    private static TokenVerdict.Active realmUser() {
        return new TokenVerdict.Active("u1", new TokenClaims(ACME_REALM, "web", "acme", "realm", Set.of()));
    }

    private static TokenVerdict.Active clientToken() {
        return new TokenVerdict.Active("svc", new TokenClaims(ACME_REALM, "api-acme", "acme", "api-client", Set.of()));
    }

    private static MockServerWebExchange exchange(RouteGroup group, String... refs) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        if (group != null) {
            exchange.getAttributes().put(GatewayAttributes.ROUTE_GROUP, group);
        }
        exchange.getAttributes().put(GatewayAttributes.SUBJECT_REFS, List.of(refs));
        return exchange;
    }

    private static RouteTarget target(boolean publicRoute) {
        return new RouteTarget("appointment", URI.create("http://appointment"), Duration.ofSeconds(10),
                DataSize.ofMegabytes(1), Optional.empty(), publicRoute, false);
    }

    private TenantGate.GateAnswer decide(MockServerWebExchange exchange, TokenVerdict.Active active) {
        return gate.decide(exchange, active).block();
    }

    private double dropped() {
        var counter = meters.find("gateway.subjectref.dropped").counter();
        return counter == null ? 0 : counter.count();
    }

    private void assertRefused(TenantGate.GateAnswer answer, ErrorCode code, String reason) {
        assertThat(answer).isInstanceOf(TenantDecision.Refuse.class);
        TenantDecision.Refuse refuse = (TenantDecision.Refuse) answer;
        assertThat(refuse.code()).isEqualTo(code);
        assertThat(refuse.reason()).isEqualTo(reason);
        assertThat(meters.get("gateway.tenant.refused").tag("reason", reason).counter().count()).isEqualTo(1.0);
    }

    @Test
    void publicRouteAdmitsWithoutTenant() {
        assertThat(decide(exchange(null), new TokenVerdict.Active("u1"))).isSameAs(TenantGate.Admit.NONE);
    }

    /**
     * A route that needs a token always has a group by the time the gate runs (TenantRouteFilter drops the target of
     * one that has none). Should that ever break, the gate refuses rather than admit the request with no tenant.
     */
    @Test
    void nonPublicTargetWithoutGroupIsRefused() {
        MockServerWebExchange exchange = exchange(null);
        exchange.getAttributes().put(GatewayAttributes.ROUTE_TARGET, target(false));

        assertRefused(decide(exchange, realmUser()), ErrorCode.INTERNAL_ERROR, "no-group");
    }

    @Test
    void publicTargetWithoutGroupAdmitsWithoutTenant() {
        MockServerWebExchange exchange = exchange(null);
        exchange.getAttributes().put(GatewayAttributes.ROUTE_TARGET, target(true));

        assertThat(decide(exchange, realmUser())).isSameAs(TenantGate.Admit.NONE);
    }

    @Test
    void platformGroupAdmitsWithoutTenant() {
        TokenVerdict.Active sharedToken =
                new TokenVerdict.Active("admin", new TokenClaims(SHARED, "web", null, null, Set.of()));

        assertThat(decide(exchange(PLATFORM_GROUP, "dr-1"), sharedToken)).isSameAs(TenantGate.Admit.NONE);
    }

    @Test
    void refusalPassesThrough() {
        TokenVerdict.Active noTenant = new TokenVerdict.Active("u1", new TokenClaims(ACME_REALM, "web", null, null, Set.of()));

        assertRefused(decide(exchange(REALM_GROUP), noTenant), ErrorCode.AUTH_REQUIRED, "no-mode");
    }

    @Test
    void realmUserAdmitsWithTenant() {
        TenantGate.Admit admit = (TenantGate.Admit) decide(exchange(REALM_GROUP), realmUser());

        assertThat(admit.tenant().id()).isEqualTo("acme");
        assertThat(admit.subjectRef()).isEmpty();
    }

    @Test
    void clientTokenSubjectRefAdmitted() {
        TenantGate.Admit admit = (TenantGate.Admit) decide(exchange(CLIENT_GROUP, "dr-001"), clientToken());

        assertThat(admit.tenant().id()).isEqualTo("acme");
        assertThat(admit.subjectRef()).contains("dr-001");
        assertThat(dropped()).isZero();
    }

    @Test
    void subjectRefTwiceIs400() {
        assertRefused(decide(exchange(CLIENT_GROUP, "dr-001", "dr-002"), clientToken()), ErrorCode.FIELD_INVALID,
                "subject-ref");
    }

    @Test
    void subjectRefBadCharactersIs400() {
        assertRefused(decide(exchange(CLIENT_GROUP, "dr 001"), clientToken()), ErrorCode.FIELD_INVALID, "subject-ref");
        assertThat(meters.get("gateway.tenant.refused").tag("reason", "subject-ref").counter().count()).isEqualTo(1.0);

        TenantGate.GateAnswer tooLong = decide(exchange(CLIENT_GROUP, "a".repeat(129)), clientToken());
        assertThat(tooLong).isInstanceOf(TenantDecision.Refuse.class);
        assertThat(((TenantDecision.Refuse) tooLong).code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(decide(exchange(CLIENT_GROUP, "a".repeat(128)), clientToken())).isInstanceOf(TenantGate.Admit.class);
    }

    @Test
    void subjectRefWithUserTokenIsDropped() {
        TenantGate.Admit admit = (TenantGate.Admit) decide(exchange(REALM_GROUP, "dr-001"), realmUser());

        assertThat(admit.tenant().id()).isEqualTo("acme");
        assertThat(admit.subjectRef()).isEmpty();
        assertThat(dropped()).isEqualTo(1.0);
    }

    @Test
    void subjectRefOnRealmGroupWithClientTokenIsDropped() {
        // a client of the tenant's realm whose token says realm: on a realm group it is no api-client token
        TokenVerdict.Active clientOfRealm = new TokenVerdict.Active("svc",
                new TokenClaims(ACME_REALM, "api-acme", "acme", "realm", Set.of()));

        TenantGate.Admit admit = (TenantGate.Admit) decide(exchange(REALM_GROUP, "dr-001"), clientOfRealm);

        assertThat(admit.subjectRef()).isEmpty();
        assertThat(dropped()).isEqualTo(1.0);
    }

    @Test
    void clientTokenOnRealmGroupIsRefusedByModeNotRelayed() {
        TenantGate.GateAnswer answer = decide(exchange(REALM_GROUP, "dr-001"), clientToken());

        assertRefused(answer, ErrorCode.TENANT_MODE_MISMATCH, "mode");
        assertThat(dropped()).isZero();
    }
}
