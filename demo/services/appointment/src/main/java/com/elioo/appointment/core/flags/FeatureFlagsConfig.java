package com.elioo.appointment.core.flags;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webflux.autoconfigure.WebFluxRegistrations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;

import com.elioo.appointment.core.config.ServiceNames;
import com.elioo.appointment.core.migrate.NotMigrating;
import com.elioo.appointment.core.security.SecurityErrorWriter;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.OpenFeatureAPI;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Feature flags, wired (P41, spec §5.1): the service's local ff4j ({@link FlagEngine}), the
 * OpenFeature provider over it, the OpenFeature {@link Client}, {@link FeatureSwitches} and the
 * route gate on every controller method and functional route: {@link FeatureGateMapping} (an
 * unreleased controller route is not matched) and {@link FeatureGate} (a switched-off route is 503;
 * an unreleased functional route is 404).
 *
 * <ul>
 *   <li>{@code elioo.flags.enabled=true}: {@link ReactiveFlagRefresher} fetches the service's flags
 *       in the background; until the first fetch arrives the code defaults apply. After a fetch it
 *       registers the service's routes (functional ones included) and switches with the flags
 *       server when {@link FlagRegistrar} says it is due (P47).</li>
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
    public WebFluxRegistrations featureGateRegistrations(Client flagsClient) {
        return new WebFluxRegistrations() {
            @Override
            public RequestMappingHandlerMapping getRequestMappingHandlerMapping() {
                return new FeatureGateMapping(flagsClient);
            }
        };
    }

    /**
     * Keeps unreleased APIs out of the open API docs, always: {@code @Unreleased} controller
     * methods, and the unreleased functional routes, read from the router functions each time the
     * document is built.
     */
    @Bean
    public UnreleasedApiDocs unreleasedApiDocs(ObjectProvider<RouterFunctionMapping> routerFunctionMappings) {
        return new UnreleasedApiDocs(() -> {
            FeatureGate.FunctionalRoutes routes = FeatureGate.FunctionalRoutes.of(routerFunctionMappings.orderedStream());
            return routes::isUnreleasedDocPath;
        });
    }

    /**
     * Refuses to start when a controller mapping other than {@link FeatureGateMapping} is installed
     * (from {@code @EnableWebFlux}, or a second mapping bean): its routes would skip the gate.
     */
    @Bean
    public SmartInitializingSingleton featureGateInstallCheck(ListableBeanFactory beans) {
        return () -> FeatureGateMapping.checkInstalled(beans.getBeansOfType(RequestMappingHandlerMapping.class));
    }

    @Bean
    public FeatureGate featureGate(Client flagsClient, SecurityErrorWriter securityErrorWriter) {
        return new FeatureGate(flagsClient, securityErrorWriter);
    }

    /**
     * When and what the service registers with the flags server (P47). The document is read when it
     * is sent, after the context is up: the controllers' routes from {@link FeatureGateMapping}
     * (none in a context without WebFlux), the functional routes from {@link FeatureGate} and the
     * switches {@link FeatureSwitches} made.
     */
    @Bean
    @NotMigrating
    @ConditionalOnBooleanProperty("elioo.flags.enabled")
    public FlagRegistrar flagRegistrar(FlagsProperties properties,
                                       ObjectProvider<RequestMappingHandlerMapping> controllerMappings,
                                       FeatureGate featureGate, FeatureSwitches featureSwitches, Clock clock,
                                       @Value("${spring.application.name}") String service) {
        return new FlagRegistrar(() -> new FlagRegistration(service, onePerFlag(Stream.concat(
                controllerMappings.stream()
                        .filter(FeatureGateMapping.class::isInstance).map(FeatureGateMapping.class::cast)
                        .flatMap(mapping -> mapping.registeredRoutes().stream()),
                featureGate.registeredRoutes().stream())), featureSwitches.registered()),
                properties.server().registerToken(), properties.registrationInterval(), clock);
    }

    /**
     * One route per flag: a flag that a controller route and a functional route both name is
     * registered once. Both are released: startup refuses an unreleased route whose flag a released
     * one names ({@link FeatureGate}); were one unreleased, the flag would register unreleased.
     */
    private static List<FlagRegistration.Route> onePerFlag(Stream<FlagRegistration.Route> routes) {
        Map<String, Boolean> released = new TreeMap<>();
        routes.forEach(route -> released.merge(route.flag(), route.released(), Boolean::logicalAnd));
        return released.entrySet().stream()
                .map(flag -> new FlagRegistration.Route(flag.getKey(), flag.getValue()))
                .toList();
    }

    @Bean
    @NotMigrating
    @ConditionalOnBooleanProperty("elioo.flags.enabled")
    public ReactiveFlagRefresher reactiveFlagRefresher(FlagsProperties properties,
                                                       FlagSnapshotUpdater flagSnapshotUpdater,
                                                       FlagRegistrar flagRegistrar,
                                                       @Value("${spring.application.name}") String service) {
        return new ReactiveFlagRefresher(properties, service, flagSnapshotUpdater, flagRegistrar);
    }
}
