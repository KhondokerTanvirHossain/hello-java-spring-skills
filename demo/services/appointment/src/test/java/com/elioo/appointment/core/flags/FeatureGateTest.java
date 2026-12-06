package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.time.Clock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping;

import com.elioo.appointment.core.flags.FeatureGate.FunctionalRoutes;
import com.elioo.appointment.core.security.SecurityErrorWriter;

import dev.openfeature.sdk.OpenFeatureAPI;
import tools.jackson.databind.json.JsonMapper;

/**
 * How the reactive gate reads functional routes at startup (P41, spec §4): the {@code Unreleased}
 * route attribute marks the route it follows or the nested group it was set on, and a marker it
 * cannot place refuses startup instead of releasing a route by mistake. It also lists the
 * functional routes a service registers with the flags server (P47).
 */
@DisplayName("FeatureGate, functional routes")
class FeatureGateTest {

    private static final String MARKER = Unreleased.class.getName();
    private static final HandlerFunction<ServerResponse> OK = request -> ServerResponse.ok().build();

    @Test
    @DisplayName("the marker applies to the route it follows, or to every route of the group it was set on")
    void markerOnRouteOrGroupIsRead() {
        RouterFunction<ServerResponse> routes = route()
                .GET("/a", OK)
                .GET("/b", OK).withAttribute(MARKER, true)
                .POST("/b", OK)
                .path("/g", group -> group.GET("/one", OK).DELETE("/two", OK)).withAttribute(MARKER, true)
                .build();

        FunctionalRoutes scanned = FunctionalRoutes.scan(routes);

        assertThat(scanned.isUnreleased("GET", "/a")).isFalse();
        assertThat(scanned.isUnreleased("GET", "/b")).isTrue();
        assertThat(scanned.isUnreleased("POST", "/b")).isFalse();
        assertThat(scanned.isUnreleased("GET", "/g/one")).isTrue();
        assertThat(scanned.isUnreleased("DELETE", "/g/two")).isTrue();
    }

    @Test
    @DisplayName("HEAD uses the GET flag unless the pattern has a HEAD route of its own")
    void headUsesTheGetFlag() {
        FunctionalRoutes scanned = FunctionalRoutes.scan(route().GET("/a", OK).HEAD("/h", OK).build());

        assertThat(scanned.flagMethod("HEAD", "/a")).isEqualTo("GET");
        assertThat(scanned.flagMethod("HEAD", "/h")).isEqualTo("HEAD");
        assertThat(scanned.flagMethod("POST", "/a")).isEqualTo("POST");
    }

    @Test
    @DisplayName("a marker on an .add() of several routes refuses startup: it would release all but the first")
    void markerOnSeveralRoutesIsRejected() {
        RouterFunction<ServerResponse> composed = route().GET("/x", OK).GET("/y", OK).build();
        RouterFunction<ServerResponse> routes = route().add(composed).withAttribute(MARKER, true).build();

        assertThatThrownBy(() -> FunctionalRoutes.scan(routes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("several routes");
    }

    @Test
    @DisplayName("a marker on a route without a path refuses startup: its flag has no pattern to name it")
    void markerOnRouteWithoutPathIsRejected() {
        RouterFunction<ServerResponse> routes = route()
                .route(RequestPredicates.method(HttpMethod.GET), OK).withAttribute(MARKER, true)
                .build();

        assertThatThrownBy(() -> FunctionalRoutes.scan(routes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("without a path");
    }

    @Test
    @DisplayName("an unreleased route whose flag a released route names too refuses startup, whatever their other predicates")
    void unreleasedRouteSharingAReleasedFlagIsRejected() {
        RouterFunction<ServerResponse> routes = route()
                .GET("/t", OK)
                .GET("/t", RequestPredicates.queryParam("draft", value -> true), OK).withAttribute(MARKER, true)
                .build();

        assertThatThrownBy(() -> FunctionalRoutes.scan(routes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("share the route flag route.GET./t")
                .hasMessageContaining("unreleased functional route GET /t")
                .hasMessageContaining("released functional route GET /t");
    }

    @Test
    @DisplayName("a route marked unreleased with a path only names every method's flag: beside a released POST it refuses startup")
    void pathOnlyUnreleasedRouteSharingAReleasedFlagIsRejected() {
        RouterFunction<ServerResponse> routes = route()
                .POST("/p", OK)
                .route(RequestPredicates.path("/p"), OK).withAttribute(MARKER, true)
                .build();

        assertThatThrownBy(() -> FunctionalRoutes.scan(routes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("share the route flag route.POST./p");
    }

    @Test
    @DisplayName("a released route with a path only names every method's flag: beside an unreleased GET it refuses startup")
    void pathOnlyReleasedRouteSharingAnUnreleasedFlagIsRejected() {
        RouterFunction<ServerResponse> routes = route()
                .route(RequestPredicates.path("/q"), OK)
                .GET("/q", RequestPredicates.headers(headers -> true), OK).withAttribute(MARKER, true)
                .build();

        assertThatThrownBy(() -> FunctionalRoutes.scan(routes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("share the route flag route.GET./q");
    }

    @Test
    @DisplayName("registeredRoutes lists the functional routes: a marked route unreleased, an .add() route released, a route without a method left out")
    void registeredRoutesIncludeFunctionalRoutes() {
        RouterFunction<ServerResponse> added = route().PUT("/api/v1/meds/patient/added/{id}", OK).build();
        RouterFunction<ServerResponse> routes = route()
                .GET("/api/v1/meds/patient/marked", OK).withAttribute(MARKER, true)
                .add(added)
                .route(RequestPredicates.path("/api/v1/meds/patient/any"), OK)
                .route(RequestPredicates.method(HttpMethod.DELETE), OK)
                .build();
        OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(RouterFunctionMapping.class, () -> new RouterFunctionMapping(routes));
            context.refresh();
            FeatureGate gate = new FeatureGate(api.getClient("meds"), new SecurityErrorWriter(Clock.systemUTC(),
                    JsonMapper.builder().build(), "https://example.org/errors/"));
            gate.setApplicationContext(context);
            gate.afterSingletonsInstantiated();

            assertThat(gate.registeredRoutes()).containsExactly(
                    new FlagRegistration.Route("route.GET./api/v1/meds/patient/marked", false),
                    new FlagRegistration.Route("route.PUT./api/v1/meds/patient/added/{id}", true));
        } finally {
            api.shutdown();
        }
    }
}
