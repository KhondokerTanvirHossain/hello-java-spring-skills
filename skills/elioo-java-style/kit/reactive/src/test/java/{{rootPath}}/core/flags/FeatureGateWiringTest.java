package {{root}}.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.webflux.autoconfigure.WebFluxAutoConfiguration;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.resource.NoResourceFoundException;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;

import {{root}}.core.config.ClockConfig;
import {{root}}.core.security.SecurityErrorWriter;

import dev.openfeature.sdk.OpenFeatureAPI;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

/**
 * The route gate fails closed when it is not wired as it must be (P41): a controller mapping other
 * than {@link FeatureGateMapping}, duplicate unreleased mappings, or an unreleased mapping equal to
 * a released one refuse startup, and an
 * {@code @Unreleased} route that reached the gate without {@link FeatureGateMapping} answers like
 * a route that does not exist.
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

    @Test
    @DisplayName("Spring Boot installs FeatureGateMapping as the controllers' mapping")
    void startsWithTheGateMapping() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(RequestMappingHandlerMapping.class)).isInstanceOf(FeatureGateMapping.class);
        });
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
