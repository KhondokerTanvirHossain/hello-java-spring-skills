package com.elioo.appointment.core.flags;

import java.time.Clock;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.autoconfigure.WebMvcRegistrations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.elioo.appointment.core.config.ServiceNames;
import com.elioo.appointment.core.migrate.NotMigrating;
import com.elioo.appointment.core.security.SecurityErrorWriter;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.OpenFeatureAPI;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Feature flags, wired (P41, spec §5.1): the service's local ff4j ({@link FlagEngine}), the
 * OpenFeature provider over it, the OpenFeature {@link Client}, {@link FeatureSwitches} and the
 * route gate on every controller route: {@link FeatureGateMapping} (an unreleased route is not
 * matched) and {@link FeatureGateInterceptor} (a switched-off route is 503).
 *
 * <ul>
 *   <li>{@code elioo.flags.enabled=true}: {@link ServletFlagRefresher} fetches the service's flags
 *       in the background; until the first fetch arrives the code defaults apply. After a fetch it
 *       registers the service's routes and switches with the flags server when
 *       {@link FlagRegistrar} says it is due (P47).</li>
 *   <li>{@code false} (the default): no refresher, no registration and no call to any server; the
 *       {@code elioo.flags.local.*} flags are loaded once.</li>
 * </ul>
 *
 * One OpenFeature API per application context ({@link OpenFeatureAPI#createIsolated()}), never
 * OpenFeature's global one: two contexts in one JVM (tests) never share a provider. The provider is
 * registered under a domain named after the service ({@code spring.application.name}). A service named
 * {@code platform} or {@code tenant} refuses to start ({@link ServiceNames}): its flags' properties would sit in the
 * tenant overrides' namespace, and its topics in the platform's.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(FlagsProperties.class)
public class FeatureFlagsConfig {

    @Bean
    public FlagEngine flagEngine(Clock clock) {
        return new FlagEngine(clock);
    }

    /**
     * Enabled, with a {@link MeterRegistry}: the refresh's meters ({@link FlagRefreshMetrics},
     * F96). Disabled, no meters: nothing is fetched, so an age would only grow.
     */
    @Bean
    public FlagSnapshotUpdater flagSnapshotUpdater(FlagEngine flagEngine, FlagsProperties properties, Clock clock,
                                                   ObjectProvider<MeterRegistry> meterRegistry) {
        if (!properties.enabled()) {
            FlagSnapshotUpdater updater = new FlagSnapshotUpdater(flagEngine);
            updater.succeeded(properties.localFlags());
            return updater;
        }
        MeterRegistry registry = meterRegistry.getIfAvailable();
        return new FlagSnapshotUpdater(flagEngine, registry == null ? null : new FlagRefreshMetrics(registry, clock));
    }

    @Bean
    public Ff4jFlagProvider ff4jFlagProvider(FlagEngine flagEngine) {
        return new Ff4jFlagProvider(flagEngine);
    }

    @Bean(destroyMethod = "shutdown")
    public OpenFeatureAPI flagsOpenFeatureApi(Ff4jFlagProvider ff4jFlagProvider,
                                              @Value("${spring.application.name}") String service) {
        ServiceNames.requireUsable(service);
        OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
        api.setProviderAndWait(service, ff4jFlagProvider);
        return api;
    }

    @Bean
    public Client flagsClient(OpenFeatureAPI flagsOpenFeatureApi, @Value("${spring.application.name}") String service) {
        return flagsOpenFeatureApi.getClient(service);
    }

    @Bean
    public FeatureSwitches featureSwitches(Client flagsClient, @Value("${spring.application.name}") String service) {
        return new FeatureSwitches(flagsClient, service);
    }

    /**
     * The controllers' handler mapping, with the route gate's hooks: an {@code @Unreleased} route
     * that is not on for the caller is not matched at all.
     */
    @Bean
    public WebMvcRegistrations featureGateRegistrations(Client flagsClient) {
        return new WebMvcRegistrations() {
            @Override
            public RequestMappingHandlerMapping getRequestMappingHandlerMapping() {
                return new FeatureGateMapping(flagsClient);
            }
        };
    }

    /** Keeps unreleased APIs out of the open API docs, always. */
    @Bean
    public UnreleasedApiDocs unreleasedApiDocs() {
        return new UnreleasedApiDocs();
    }

    /**
     * Refuses to start when a controller mapping other than {@link FeatureGateMapping} is installed
     * (from {@code @EnableWebMvc}, or a second mapping bean): its routes would skip the gate.
     */
    @Bean
    public SmartInitializingSingleton featureGateInstallCheck(ListableBeanFactory beans) {
        return () -> FeatureGateMapping.checkInstalled(beans.getBeansOfType(RequestMappingHandlerMapping.class));
    }

    @Bean
    public FeatureGateInterceptor featureGateInterceptor(Client flagsClient, SecurityErrorWriter securityErrorWriter) {
        return new FeatureGateInterceptor(flagsClient, securityErrorWriter);
    }

    /** Puts the switch on every matched controller route, after handler mapping. */
    @Bean
    public WebMvcConfigurer featureGateConfigurer(FeatureGateInterceptor featureGateInterceptor) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(featureGateInterceptor);
            }
        };
    }

    /**
     * When and what the service registers with the flags server (P47). The document is read when it
     * is sent, after the context is up: the controllers' routes from {@link FeatureGateMapping}
     * (none in a context without Spring MVC) and the switches {@link FeatureSwitches} made.
     */
    @Bean
    @NotMigrating
    @ConditionalOnBooleanProperty("elioo.flags.enabled")
    public FlagRegistrar flagRegistrar(FlagsProperties properties, ObjectProvider<FeatureGateMapping> mappings,
                                       FeatureSwitches featureSwitches, Clock clock,
                                       @Value("${spring.application.name}") String service) {
        return new FlagRegistrar(() -> new FlagRegistration(service,
                mappings.stream().flatMap(mapping -> mapping.registeredRoutes().stream()).toList(),
                featureSwitches.registered()),
                properties.server().registerToken(), properties.registrationInterval(), clock);
    }

    @Bean
    @NotMigrating
    @ConditionalOnBooleanProperty("elioo.flags.enabled")
    public ServletFlagRefresher servletFlagRefresher(RestClient.Builder restClientBuilder, FlagsProperties properties,
                                                     FlagSnapshotUpdater flagSnapshotUpdater,
                                                     FlagRegistrar flagRegistrar,
                                                     @Value("${spring.application.name}") String service) {
        return new ServletFlagRefresher(restClientBuilder, properties, service, flagSnapshotUpdater, flagRegistrar);
    }
}
