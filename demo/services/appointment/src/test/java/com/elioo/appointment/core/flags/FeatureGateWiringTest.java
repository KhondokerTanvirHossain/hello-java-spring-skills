package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.webflux.autoconfigure.WebFluxAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.util.StopWatch;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.reactive.resource.NoResourceFoundException;
import org.springframework.web.reactive.result.method.RequestMappingInfo;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;

import com.elioo.appointment.core.config.ClockConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;

import dev.openfeature.sdk.OpenFeatureAPI;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

/**
 * The route gate fails closed when it is not wired as it must be (P41): a controller mapping other
 * than {@link FeatureGateMapping}, duplicate unreleased mappings, or an unreleased mapping equal to
 * a released one refuse startup, and an
 * {@code @Unreleased} route that reached the gate without {@link FeatureGateMapping} answers like
 * a route that does not exist. It also lists the routes a service registers with the flags server
 * (P47).
 */
@DisplayName("Route gate wiring")
class FeatureGateWiringTest {

    private static final SecurityErrorWriter WRITER =
            new SecurityErrorWriter(Clock.systemUTC(), JsonMapper.builder().build(), "https://example.org/errors/");

    private final ReactiveWebApplicationContextRunner runner = new ReactiveWebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WebFluxAutoConfiguration.class))
            .withUserConfiguration(ClockConfig.class, FeatureFlagsConfig.class)
            .withBean(SecurityErrorWriter.class, () -> WRITER)
            .withPropertyValues("spring.application.name=meds", "elioo.flags.refresh-interval=1h",
                    "elioo.flags.server.connect-timeout=1s", "elioo.flags.server.response-timeout=1s");

    /** Two unreleased routes with the same path and method. */
    @RestController
    static class DuplicateRoutes {

        @Unreleased
        @GetMapping("/api/v1/meds/patient/dup")
        String first() {
            return "first";
        }

        @Unreleased
        @GetMapping("/api/v1/meds/patient/dup")
        String second() {
            return "second";
        }
    }

    /** A released route and an unreleased one with the same path and method. */
    @RestController
    static class ShadowingRoutes {

        @GetMapping("/api/v1/meds/patient/shadowed")
        String released() {
            return "released";
        }

        @Unreleased
        @GetMapping("/api/v1/meds/patient/shadowed")
        String unreleased() {
            return "unreleased";
        }
    }

    /** A released route and an unreleased one whose patterns differ only in a variable's name. */
    @RestController
    static class RenamedVariableRoutes {

        @GetMapping("/api/v1/meds/patient/renamed/{id}")
        String released() {
            return "released";
        }

        @Unreleased
        @GetMapping("/api/v1/meds/patient/renamed/{key}")
        String unreleased() {
            return "unreleased";
        }
    }

    /** The routes a service registers: one released, one unreleased, one that names no method. */
    @RestController
    static class RegisteredRoutes {

        @GetMapping("/api/v1/meds/patient/a")
        String a() {
            return "a";
        }

        @Unreleased
        @PostMapping("/api/v1/meds/patient/b/{id}")
        String b(@PathVariable String id) {
            return id;
        }

        @RequestMapping("/api/v1/meds/patient/any")
        String any() {
            return "any";
        }
    }

    /** One route flag from a released mapping and an unreleased one that differ only in their params. */
    @RestController
    static class ReleasedAndUnreleasedOfOneFlag {

        @GetMapping("/api/v1/meds/patient/c")
        String released() {
            return "released";
        }

        @Unreleased
        @GetMapping(path = "/api/v1/meds/patient/c", params = "draft")
        String unreleased() {
            return "unreleased";
        }
    }

    /** A released route and an unreleased one that declares no method, so it names every method's flag. */
    @RestController
    static class MethodlessUnreleasedOfOneFlag {

        @GetMapping("/api/v1/meds/patient/m")
        String released() {
            return "released";
        }

        @Unreleased
        @RequestMapping(path = "/api/v1/meds/patient/m", params = "draft")
        String unreleased() {
            return "unreleased";
        }
    }

    /** A released route that declares no method and an unreleased one of a method, on one path. */
    @RestController
    static class MethodlessReleasedOfOneFlag {

        @RequestMapping("/api/v1/meds/patient/n")
        String released() {
            return "released";
        }

        @Unreleased
        @PostMapping(path = "/api/v1/meds/patient/n", headers = "X-Draft")
        String unreleased() {
            return "unreleased";
        }
    }

    /** A released route and an unreleased one on one path with another method: two flags. */
    @RestController
    static class OtherMethodOfOnePath {

        @GetMapping("/api/v1/meds/patient/o")
        String released() {
            return "released";
        }

        @Unreleased
        @PostMapping("/api/v1/meds/patient/o")
        String unreleased() {
            return "unreleased";
        }
    }

    /** An unreleased controller route, by its params, whose flag a released functional route names. */
    @RestController
    static class UnreleasedControllerOfAFunctionalFlag {

        @Unreleased
        @GetMapping(path = "/api/v1/meds/patient/x", params = "draft")
        String unreleased() {
            return "unreleased";
        }

        @Bean
        RouterFunction<ServerResponse> releasedRoutes() {
            return route().GET("/api/v1/meds/patient/x", request -> ServerResponse.ok().build()).build();
        }
    }

    /** A released controller route whose flag an unreleased functional route, by a query param, names. */
    @RestController
    static class UnreleasedFunctionalOfAControllerFlag {

        @GetMapping("/api/v1/meds/patient/y")
        String released() {
            return "released";
        }

        @Bean
        RouterFunction<ServerResponse> unreleasedRoutes() {
            return route()
                    .GET("/api/v1/meds/patient/y", RequestPredicates.queryParam("draft", value -> true),
                            request -> ServerResponse.ok().build())
                    .withAttribute(Unreleased.class.getName(), true)
                    .build();
        }
    }

    /** A released controller GET and an unreleased functional route with a path only, so every method's flag. */
    @RestController
    static class PathOnlyUnreleasedFunctionalOfAControllerFlag {

        @GetMapping("/api/v1/meds/patient/w")
        String released() {
            return "released";
        }

        @Bean
        RouterFunction<ServerResponse> unreleasedRoutes() {
            return route()
                    .route(RequestPredicates.path("/api/v1/meds/patient/w"), request -> ServerResponse.ok().build())
                    .withAttribute(Unreleased.class.getName(), true)
                    .build();
        }
    }

    /** An unreleased controller route that declares no method, beside a released functional POST. */
    @RestController
    static class MethodlessUnreleasedControllerOfAFunctionalFlag {

        @Unreleased
        @RequestMapping(path = "/api/v1/meds/patient/v", headers = "X-Draft")
        String unreleased() {
            return "unreleased";
        }

        @Bean
        RouterFunction<ServerResponse> releasedRoutes() {
            return route().POST("/api/v1/meds/patient/v", request -> ServerResponse.ok().build()).build();
        }
    }

    /** A released controller GET and an unreleased functional POST of one path: two flags. */
    @RestController
    static class OtherMethodAcrossKinds {

        @GetMapping("/api/v1/meds/patient/u")
        String released() {
            return "released";
        }

        @Bean
        RouterFunction<ServerResponse> unreleasedRoutes() {
            return route().POST("/api/v1/meds/patient/u", request -> ServerResponse.ok().build())
                    .withAttribute(Unreleased.class.getName(), true)
                    .build();
        }
    }

    @Test
    @DisplayName("an unreleased controller route whose flag a released functional route names refuses startup")
    void unreleasedControllerSharingAFunctionalFlagRefusesStartup() {
        runner.withUserConfiguration(UnreleasedControllerOfAFunctionalFlag.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("share the route flag route.GET./api/v1/meds/patient/x")
                        .hasStackTraceContaining("UnreleasedControllerOfAFunctionalFlag#unreleased")
                        .hasStackTraceContaining("released functional route GET /api/v1/meds/patient/x"));
    }

    @Test
    @DisplayName("an unreleased functional route whose flag a released controller route names refuses startup")
    void unreleasedFunctionalSharingAControllerFlagRefusesStartup() {
        runner.withUserConfiguration(UnreleasedFunctionalOfAControllerFlag.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("share the route flag route.GET./api/v1/meds/patient/y")
                        .hasStackTraceContaining("unreleased functional route GET /api/v1/meds/patient/y")
                        .hasStackTraceContaining("UnreleasedFunctionalOfAControllerFlag#released"));
    }

    @Test
    @DisplayName("across kinds, a path-only functional route or a method-less mapping names every method's flag: both refuse startup")
    void methodlessRoutesAcrossKindsRefuseStartup() {
        runner.withUserConfiguration(PathOnlyUnreleasedFunctionalOfAControllerFlag.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("share the route flag route.GET./api/v1/meds/patient/w"));
        runner.withUserConfiguration(MethodlessUnreleasedControllerOfAFunctionalFlag.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("share the route flag route.POST./api/v1/meds/patient/v"));
    }

    @Test
    @DisplayName("a released controller route and an unreleased functional route of one path with different methods start")
    void otherMethodAcrossKindsStarts() {
        runner.withUserConfiguration(OtherMethodAcrossKinds.class).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("registeredRoutes lists every controller route by method and pattern; no-method mappings and framework handlers are left out")
    void registeredRoutesListEveryControllerRoute() {
        runner.withUserConfiguration(RegisteredRoutes.class).run(context -> {
            FeatureGateMapping mapping = context.getBean(FeatureGateMapping.class);
            // A handler of a type under org.springframework., as a library's controller would be.
            mapping.registerMapping(RequestMappingInfo.paths("/api/v1/meds/patient/framework")
                    .methods(RequestMethod.GET).build(), new StopWatch(), StopWatch.class.getMethod("prettyPrint"));
            assertThat(mapping.getHandlerMethods().values()).as("the framework's handler is mapped")
                    .anyMatch(handler -> handler.getBeanType() == StopWatch.class);

            assertThat(mapping.registeredRoutes()).containsExactly(
                    new FlagRegistration.Route("route.GET./api/v1/meds/patient/a", true),
                    new FlagRegistration.Route("route.POST./api/v1/meds/patient/b/{id}", false));
        });
    }

    @Test
    @DisplayName("an unreleased mapping that differs from a released one only in params refuses startup: one flag cannot keep one hidden and the other on")
    void unreleasedMappingSharingAReleasedFlagRefusesStartup() {
        runner.withUserConfiguration(ReleasedAndUnreleasedOfOneFlag.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("share the route flag route.GET./api/v1/meds/patient/c")
                        .hasStackTraceContaining("ReleasedAndUnreleasedOfOneFlag#released")
                        .hasStackTraceContaining("ReleasedAndUnreleasedOfOneFlag#unreleased"));
    }

    @Test
    @DisplayName("an unreleased mapping that declares no method names every method's flag: beside a released GET it refuses startup")
    void methodlessUnreleasedMappingSharingAReleasedFlagRefusesStartup() {
        runner.withUserConfiguration(MethodlessUnreleasedOfOneFlag.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("share the route flag route.GET./api/v1/meds/patient/m")
                        .hasStackTraceContaining("MethodlessUnreleasedOfOneFlag#released")
                        .hasStackTraceContaining("MethodlessUnreleasedOfOneFlag#unreleased"));
    }

    @Test
    @DisplayName("a released mapping that declares no method names every method's flag: beside an unreleased POST it refuses startup")
    void methodlessReleasedMappingSharingAnUnreleasedFlagRefusesStartup() {
        runner.withUserConfiguration(MethodlessReleasedOfOneFlag.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("share the route flag route.POST./api/v1/meds/patient/n")
                        .hasStackTraceContaining("MethodlessReleasedOfOneFlag#released")
                        .hasStackTraceContaining("MethodlessReleasedOfOneFlag#unreleased"));
    }

    @Test
    @DisplayName("a released and an unreleased mapping of one path with different methods start: they name two flags")
    void otherMethodOfOnePathStarts() {
        runner.withUserConfiguration(OtherMethodOfOnePath.class).run(context ->
                assertThat(context.getBean(FeatureGateMapping.class).registeredRoutes()).isEqualTo(List.of(
                        new FlagRegistration.Route("route.GET./api/v1/meds/patient/o", true),
                        new FlagRegistration.Route("route.POST./api/v1/meds/patient/o", false))));
    }

    @Test
    @DisplayName("Spring Boot installs FeatureGateMapping as the controllers' mapping")
    void startsWithTheGateMapping() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(RequestMappingHandlerMapping.class)).isInstanceOf(FeatureGateMapping.class);
        });
    }

    @Test
    @DisplayName("a service named platform or tenant refuses startup, naming the setting: those names are reserved")
    void reservedServiceNameRefusesStartup() {
        for (String reserved : new String[] {"platform", "tenant"}) {
            runner.withPropertyValues("spring.application.name=" + reserved)
                    .run(context -> assertThat(context).hasFailed().getFailure()
                            .hasStackTraceContaining("spring.application.name must not be platform or tenant"));
        }
    }

    @Test
    @DisplayName("another RequestMappingHandlerMapping bean refuses startup: its routes would skip the gate")
    void anotherRequestMappingHandlerMappingRefusesStartup() {
        runner.withBean("plainMapping", RequestMappingHandlerMapping.class, RequestMappingHandlerMapping::new)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("plainMapping").hasStackTraceContaining("FeatureGateMapping"));
    }

    @Test
    @DisplayName("two unreleased mappings of one path and method are ambiguous at startup, as without the gate")
    void duplicateUnreleasedMappingsAreAmbiguous() {
        runner.withUserConfiguration(DuplicateRoutes.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("Ambiguous mapping"));
    }

    @Test
    @DisplayName("an unreleased mapping equal to a released one refuses startup: it would shadow the released route")
    void unreleasedMappingEqualToReleasedOneRefusesStartup() {
        runner.withUserConfiguration(ShadowingRoutes.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("Ambiguous mapping")
                        .hasStackTraceContaining("ShadowingRoutes#released")
                        .hasStackTraceContaining("ShadowingRoutes#unreleased"));
    }

    @Test
    @DisplayName("an unreleased mapping that differs from a released one only in a variable's name refuses startup")
    void unreleasedMappingWithRenamedVariableRefusesStartup() {
        runner.withUserConfiguration(RenamedVariableRoutes.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("Ambiguous mapping")
                        .hasStackTraceContaining("RenamedVariableRoutes#released")
                        .hasStackTraceContaining("RenamedVariableRoutes#unreleased")
                        .hasStackTraceContaining("GET /api/v1/meds/patient/renamed/{}"));
    }

    @Test
    @DisplayName("an @Unreleased route that reached the gate without FeatureGateMapping answers like a missing route")
    void unreleasedRouteMatchedElsewhereIsMissing() throws Exception {
        OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
        api.setProviderAndWait("meds", new Ff4jFlagProvider(new FlagEngine(Clock.systemUTC())));
        HandlerMethod handler = new HandlerMethod(new DuplicateRoutes(), DuplicateRoutes.class.getDeclaredMethod("first"));
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("elsewhere", HandlerMapping.class, () -> exchange -> Mono.just(handler));
            context.refresh();
            FeatureGate gate = new FeatureGate(api.getClient("meds"), WRITER);
            gate.setApplicationContext(context);
            gate.afterSingletonsInstantiated();

            StepVerifier.create(gate.getHandler(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/meds/patient/dup"))))
                    .expectError(NoResourceFoundException.class)
                    .verify();
        } finally {
            api.shutdown();
        }
    }
}
