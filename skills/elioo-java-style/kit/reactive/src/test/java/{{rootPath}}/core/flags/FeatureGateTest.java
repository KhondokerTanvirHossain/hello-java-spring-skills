package {{root}}.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import {{root}}.core.flags.FeatureGate.FunctionalRoutes;

/**
 * How the reactive gate reads functional routes at startup (P41, spec §4): the {@code Unreleased}
 * route attribute marks the route it follows or the nested group it was set on, and a marker it
 * cannot place refuses startup instead of releasing a route by mistake.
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
}
