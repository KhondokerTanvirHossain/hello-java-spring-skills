package {{root}}.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import {{root}}.core.config.ClockConfig;
import {{root}}.core.security.SecurityErrorWriter;

import dev.openfeature.sdk.OpenFeatureAPI;
import tools.jackson.databind.json.JsonMapper;

/**
 * The route gate fails closed when it is not wired as it must be (P41): a controller mapping other
 * than {@link FeatureGateMapping}, Ant path matching, or duplicate unreleased mappings refuse
 * startup, and an {@code @Unreleased} route that reached the gate without {@link FeatureGateMapping}
 * answers like a route that does not exist.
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
}
