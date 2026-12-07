package com.elioo.gateway.route;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.util.unit.DataSize;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.route.GatewayProperties.RouteRateLimit;
import com.elioo.gateway.route.GatewayProperties.ServiceRoute;

class RouteTableTest {

    private static final URI BASE = URI.create("http://appointment:8080");
    private static final URI V1 = URI.create("http://appointment-v1:8080");

    private final ServiceRoute appointment = new ServiceRoute(BASE, Map.of("v1", V1),
            Map.of("GET /api/v2/appointment/admin/reports/**", Duration.ofSeconds(30)), null,
            Map.of("POST /api/v2/appointment/patient/bookings", new RouteRateLimit(5)),
            Map.of("POST /api/v2/appointment/patient/documents/**", DataSize.ofMegabytes(10)));
    private final GatewayProperties properties = new GatewayProperties(Map.of("appointment", appointment),
            Duration.ofSeconds(1), Duration.ofSeconds(10), DataSize.ofMegabytes(1));
    private final KeycloakEndpoints keycloak = KeycloakEndpoints.of(URI.create("https://auth.example/realms/demo"),
            URI.create("http://keycloak:8080"));
    private final RouteTable table = new RouteTable(properties, Optional.of(keycloak));

    private Optional<RouteTarget> resolve(HttpMethod method, String path) {
        return table.resolve(MockServerHttpRequest.method(method, "http://app.example" + path).build());
    }

    @Test
    void versionRouting() {
        RouteTarget v1 = resolve(HttpMethod.GET, "/api/v1/appointment/patient/x").orElseThrow();
        RouteTarget v2 = resolve(HttpMethod.GET, "/api/v2/appointment/patient/x").orElseThrow();

        assertThat(v1.routeId()).isEqualTo("appointment-v1");
        assertThat(v1.uri()).isEqualTo(V1);
        assertThat(v2.routeId()).isEqualTo("appointment");
        assertThat(v2.uri()).isEqualTo(BASE);
    }

    @Test
    void slowRouteHasOwnIdAndTimeout() {
        RouteTarget slow = resolve(HttpMethod.GET, "/api/v2/appointment/admin/reports/monthly").orElseThrow();

        assertThat(slow.routeId()).isEqualTo("appointment:GET /api/v2/appointment/admin/reports/**");
        assertThat(slow.responseTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(resolve(HttpMethod.POST, "/api/v2/appointment/admin/reports/monthly").orElseThrow().routeId())
                .isEqualTo("appointment");
    }

    @Test
    void slowRouteOnAVersionedPathGoesToThatVersionsDeployment() {
        ServiceRoute route = new ServiceRoute(BASE, Map.of("v1", V1),
                Map.of("GET /api/v1/appointment/admin/reports/**", Duration.ofSeconds(30),
                        "GET /api/v2/appointment/admin/reports/**", Duration.ofSeconds(40)),
                null, null, null);
        RouteTable versioned = new RouteTable(new GatewayProperties(Map.of("appointment", route),
                Duration.ofSeconds(1), Duration.ofSeconds(10), DataSize.ofMegabytes(1)), Optional.empty());

        RouteTarget v1 = versioned.resolve(MockServerHttpRequest
                .get("http://app.example/api/v1/appointment/admin/reports/a").build()).orElseThrow();
        RouteTarget v2 = versioned.resolve(MockServerHttpRequest
                .get("http://app.example/api/v2/appointment/admin/reports/a").build()).orElseThrow();

        assertThat(v1.routeId()).isEqualTo("appointment:GET /api/v1/appointment/admin/reports/**");
        assertThat(v1.uri()).isEqualTo(V1);
        assertThat(v2.routeId()).isEqualTo("appointment:GET /api/v2/appointment/admin/reports/**");
        assertThat(v2.uri()).isEqualTo(BASE);
        // the route that serves the request is built from the same address
        assertThat(versioned.targets()).filteredOn(t -> t.routeId().equals(v1.routeId()))
                .extracting(RouteTarget::uri).containsExactly(V1);
        assertThat(versioned.targets()).filteredOn(t -> t.routeId().equals(v2.routeId()))
                .extracting(RouteTarget::uri).containsExactly(BASE);
    }

    @Test
    void defaultTimeoutIs10s() {
        assertThat(resolve(HttpMethod.GET, "/api/v2/appointment/patient/x").orElseThrow().responseTimeout())
                .isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void serviceTimeoutBeatsTheDefault() {
        ServiceRoute own = new ServiceRoute(BASE, null, null, Duration.ofSeconds(3), null, null);
        RouteTable custom = new RouteTable(new GatewayProperties(Map.of("appointment", own), Duration.ofSeconds(1),
                Duration.ofSeconds(10), DataSize.ofMegabytes(1)), Optional.empty());

        assertThat(custom.resolve(MockServerHttpRequest.get("http://app.example/api/v1/appointment/patient/x").build())
                .orElseThrow().responseTimeout()).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void bodyLimitOverride() {
        assertThat(resolve(HttpMethod.POST, "/api/v2/appointment/patient/documents/1").orElseThrow().bodyLimit())
                .isEqualTo(DataSize.ofMegabytes(10));
        assertThat(resolve(HttpMethod.POST, "/api/v2/appointment/patient/other").orElseThrow().bodyLimit())
                .isEqualTo(DataSize.ofMegabytes(1));
    }

    @Test
    void rateLimitMatchesItsRouteOnly() {
        assertThat(resolve(HttpMethod.POST, "/api/v2/appointment/patient/bookings").orElseThrow().rateLimit())
                .contains(new RouteRateLimit(5));
        assertThat(resolve(HttpMethod.GET, "/api/v2/appointment/patient/bookings").orElseThrow().rateLimit())
                .isEmpty();
    }

    @Test
    void publicRoleMakesAPublicRoute() {
        assertThat(resolve(HttpMethod.GET, "/api/v2/appointment/public/slots").orElseThrow().publicRoute()).isTrue();
        assertThat(resolve(HttpMethod.GET, "/api/v2/appointment/patient/slots").orElseThrow().publicRoute()).isFalse();
    }

    @Test
    void unknownServiceIsEmpty() {
        assertThat(resolve(HttpMethod.GET, "/api/v2/billing/patient/x")).isEmpty();
    }

    @Test
    void flagsServerIsNeverATarget() {
        assertThat(resolve(HttpMethod.GET, "/ff4j/store/groups/x")).isEmpty();
    }

    @Test
    void actuatorPathsAreNotRouted() {
        assertThat(resolve(HttpMethod.GET, "/actuator/health")).isEmpty();
        assertThat(resolve(HttpMethod.GET, "/api/v1/appointment/actuator/health")).isEmpty();
    }

    @Test
    void trickPathsAreNotRouted() {
        assertThat(resolve(HttpMethod.GET, "/api/v2/appointment/patient/..%2F..%2Fx")).isEmpty();
    }

    @Test
    void authHostResolvesOnlyTheAllowlist() {
        RouteTarget ok = table.resolve(MockServerHttpRequest
                .get("http://auth.example/realms/demo/protocol/openid-connect/auth").header("Host", "auth.example").build()).orElseThrow();

        assertThat(ok.routeId()).isEqualTo("auth-host");
        assertThat(ok.uri()).isEqualTo(keycloak.internalUrl());
        assertThat(ok.publicRoute()).isTrue();
        assertThat(ok.authHost()).isTrue();
        assertThat(table.resolve(MockServerHttpRequest.get("http://auth.example/admin/master/console/").header("Host", "auth.example").build()))
                .isEmpty();
        // an API path on the auth host is not an app route
        assertThat(table.resolve(MockServerHttpRequest.get("http://auth.example/api/v2/appointment/patient/x").header("Host", "auth.example")
                .build())).isEmpty();
        // the allowlist's paths are not routes on the app host
        assertThat(resolve(HttpMethod.GET, "/realms/demo/protocol/openid-connect/auth")).isEmpty();
    }

    @Test
    void targetsListEveryDistinctRoute() {
        List<String> ids = table.targets().stream().map(RouteTarget::routeId).toList();

        assertThat(ids).containsExactlyInAnyOrder("appointment", "appointment-v1",
                "appointment:GET /api/v2/appointment/admin/reports/**", "auth-host");
    }

    @Test
    void propertiesRefuseBadKeys() {
        URI uri = BASE;
        assertThatThrownBy(() -> new ServiceRoute(uri, Map.of("1", V1), null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ServiceRoute(uri, null, Map.of("FETCH /x", Duration.ofSeconds(1)), null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayProperties(Map.of("Appointment", appointment), null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
