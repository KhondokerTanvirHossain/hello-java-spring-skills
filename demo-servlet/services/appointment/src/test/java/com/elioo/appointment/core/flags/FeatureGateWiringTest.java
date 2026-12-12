package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.util.List;

import jakarta.servlet.DispatcherType;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.BasicErrorController;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.util.ServletRequestPathUtils;

import com.elioo.appointment.core.config.ClockConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;

import dev.openfeature.sdk.OpenFeatureAPI;
import tools.jackson.databind.json.JsonMapper;

/**
 * The route gate fails closed when it is not wired as it must be (P41): a controller mapping other
 * than {@link FeatureGateMapping}, Ant path matching, duplicate unreleased mappings, or an
 * unreleased mapping equal to a released one (path variables aside) refuse startup; an {@code @Unreleased} route that
 * reached the gate without {@link FeatureGateMapping} answers like a route that does not exist; and
 * a FORWARD or ERROR dispatch is never decided on the original dispatch's match. It also lists the
 * routes a service registers with the flags server (P47).
 */
@DisplayName("Route gate wiring")
class FeatureGateWiringTest {

    private static final SecurityErrorWriter WRITER =
            new SecurityErrorWriter(Clock.systemUTC(), JsonMapper.builder().build(), "https://example.org/errors/");

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WebMvcAutoConfiguration.class))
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

    /** One released route. */
    @RestController
    static class OneRoute {

        @GetMapping("/api/v1/meds/patient/one")
        String one() {
            return "one";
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

    @Test
    @DisplayName("registeredRoutes lists every controller route by method and pattern; no-method mappings and Boot's error controller are left out")
    void registeredRoutesListEveryControllerRoute() {
        runner.withConfiguration(AutoConfigurations.of(DispatcherServletAutoConfiguration.class,
                        ErrorMvcAutoConfiguration.class))
                .withUserConfiguration(RegisteredRoutes.class)
                .run(context -> {
                    FeatureGateMapping mapping = context.getBean(FeatureGateMapping.class);
                    assertThat(mapping.getHandlerMethods().values()).as("Boot's error controller is mapped")
                            .anyMatch(handler -> handler.getBeanType() == BasicErrorController.class);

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
    @DisplayName("Ant path matching refuses startup: the gate names flags by path pattern")
    void antPathMatcherRefusesStartup() {
        runner.withPropertyValues("spring.mvc.pathmatch.matching-strategy=ant-path-matcher")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("path-pattern-parser"));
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
        try {
            FeatureGateInterceptor gate = new FeatureGateInterceptor(api.getClient("meds"), WRITER);
            HandlerMethod handler = new HandlerMethod(new DuplicateRoutes(), DuplicateRoutes.class.getDeclaredMethod("first"));

            assertThatThrownBy(() -> gate.preHandle(new MockHttpServletRequest("GET", "/api/v1/meds/patient/dup"),
                    new MockHttpServletResponse(), handler)).isInstanceOf(NoResourceFoundException.class);
        } finally {
            api.shutdown();
        }
    }

    @Test
    @DisplayName("a FORWARD or ERROR dispatch never decides on an earlier dispatch's match: each lookup starts without it")
    void eachLookupStartsWithoutAnEarlierDispatchsMatch() {
        runner.withUserConfiguration(OneRoute.class).run(context -> {
            FeatureGateMapping mapping = context.getBean(FeatureGateMapping.class);
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/meds/patient/elsewhere");
            request.setDispatcherType(DispatcherType.ERROR);
            request.setAttribute(FeatureGateMapping.ROUTE_FLAG, "route.GET./api/v1/meds/patient/original");
            request.setAttribute(FeatureGateMapping.ROUTE_UNRELEASED, true);
            ServletRequestPathUtils.parseAndCache(request);

            assertThat(mapping.getHandler(request)).isNull();
            assertThat(request.getAttribute(FeatureGateMapping.ROUTE_FLAG)).isNull();
            assertThat(request.getAttribute(FeatureGateMapping.ROUTE_UNRELEASED)).isNull();

            request.setRequestURI("/api/v1/meds/patient/one");
            ServletRequestPathUtils.parseAndCache(request);
            assertThat(mapping.getHandler(request)).isNotNull();
            assertThat(request.getAttribute(FeatureGateMapping.ROUTE_FLAG)).isEqualTo("route.GET./api/v1/meds/patient/one");
            assertThat(request.getAttribute(FeatureGateMapping.ROUTE_UNRELEASED)).isEqualTo(false);
        });
    }

    @Test
    @DisplayName("an @Unreleased route matched elsewhere on a FORWARD dispatch is missing, whatever the earlier dispatch matched")
    void staleMatchOfAnEarlierDispatchIsIgnored() throws Exception {
        OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
        api.setProviderAndWait("meds", new Ff4jFlagProvider(new FlagEngine(Clock.systemUTC())));
        try {
            FeatureGateInterceptor gate = new FeatureGateInterceptor(api.getClient("meds"), WRITER);
            HandlerMethod handler = new HandlerMethod(new DuplicateRoutes(), DuplicateRoutes.class.getDeclaredMethod("first"));
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/meds/patient/dup");
            request.setDispatcherType(DispatcherType.FORWARD);
            // Left by the original dispatch, which matched a released route with no flag.
            request.setAttribute(FeatureGateMapping.ROUTE_FLAG, "route.GET./api/v1/meds/patient/original");
            request.setAttribute(FeatureGateMapping.ROUTE_UNRELEASED, false);

            assertThatThrownBy(() -> gate.preHandle(request, new MockHttpServletResponse(), handler))
                    .isInstanceOf(NoResourceFoundException.class);
        } finally {
            api.shutdown();
        }
    }
}
