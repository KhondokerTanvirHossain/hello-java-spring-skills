package com.elioo.appointment.core.flags;

import java.time.Clock;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.ff4j.FF4j;
import org.ff4j.core.Feature;
import org.ff4j.core.FlippingExecutionContext;
import org.ff4j.core.FlippingStrategy;
import org.ff4j.property.Property;
import org.ff4j.property.PropertyString;
import org.ff4j.property.store.InMemoryPropertyStore;
import org.ff4j.security.AbstractAuthorizationManager;
import org.ff4j.store.InMemoryFeatureStore;
import org.ff4j.strategy.ClientFilterStrategy;
import org.ff4j.strategy.ServerFilterStrategy;
import org.ff4j.strategy.el.ExpressionFlipStrategy;
import org.ff4j.utils.IOUtil;

import com.elioo.appointment.core.security.Caller;

import lombok.extern.slf4j.Slf4j;

/**
 * The service's local ff4j instance (P41, spec §5.2): every flag check asks it, so the rules are
 * ff4j's own and no check does I/O. A refresh builds a new {@link FF4j} on ff4j's in-memory
 * feature and property stores and swaps it in whole; a check reads the reference once and
 * finishes on the instance it read, with no lock.
 *
 * <p>The caller goes into ff4j's {@link FlippingExecutionContext}: {@code userId}, {@code roles},
 * and the id again under {@code clientHostName}, the key ff4j's whitelist and blacklist strategies
 * match. A feature's permissions are
 * checked against the caller's roles through an ff4j {@code AuthorizationsManager}; an anonymous
 * caller has no roles, so a feature with permissions is off for it.
 *
 * <p>Three ff4j strategies are swapped at load time for kit equivalents of the same semantics,
 * because ff4j's keep shared static state or do I/O on every check:
 * <ul>
 *   <li>the expression strategy, as {@link LocalExpressionStrategy};</li>
 *   <li>the server filter, as {@link LocalServerFilterStrategy}, with the local host name resolved
 *       once per {@link #replace};</li>
 *   <li>office hours, as {@link LocalOfficeHourStrategy}, in the {@link Clock}'s zone.</li>
 * </ul>
 *
 * <p>Fail-closed, since a flag only ever narrows: a strategy that cannot be configured (wrong
 * type, bad parameters) makes its feature off, and so does a strategy that fails while evaluating
 * (a whitelist asked about an anonymous caller, for one). A strategy class the service does not
 * have is the one exception (spec §5.2): the feature answers its {@code enable} value.
 */
@Slf4j
public final class FlagEngine {

    /** Execution-context key of the caller's id. */
    public static final String USER_ID = "userId";

    /** Execution-context key of the caller's roles (a {@code Set<String>}). */
    public static final String ROLES = "roles";

    private final Clock clock;
    private final Supplier<String> localHostName;
    private final CallerRoles callerRoles = new CallerRoles();
    private final Set<String> missingStrategiesLogged = ConcurrentHashMap.newKeySet();
    private final Set<String> failedStrategiesLogged = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean hostNameFailureLogged = new AtomicBoolean();
    private final AtomicReference<Snapshot> current;

    public FlagEngine(Clock clock) {
        this(clock, IOUtil::resolveHostName);
    }

    /** {@code localHostName} is asked at most once per {@link #replace}, never during a check. */
    FlagEngine(Clock clock, Supplier<String> localHostName) {
        this.clock = clock;
        this.localHostName = localHostName;
        this.current = new AtomicReference<>(snapshot(Map.of(), Map.of()));
    }

    /** Swaps the whole local ff4j for one holding {@code document}; called by the refresher only. */
    public void replace(FlagDocument document) {
        current.set(snapshot(localFeatures(document), document.properties()));
        log.debug("Flags replaced: features={}, properties={}", document.features().size(),
                document.properties().size());
    }

    /**
     * Whether {@code feature} is on for {@code caller} ({@code null} = anonymous); empty when the
     * snapshot has no such feature, so the caller's own default applies.
     *
     * <p>A caller with a tenant first reads the property {@code tenant.<slug>.<feature>} (P51, R11,
     * {@link TenantFlagProperty}): it replaces only the feature's on/off state. {@code false} is off;
     * {@code true} is the feature evaluated as enabled, so its permissions and strategy still narrow it.
     * Every other feature keeps its global state there: an expression naming one reads that state, not
     * the tenant's override of it. No tenant, no property or a value that is not a boolean leaves the
     * global state.
     */
    public Optional<Boolean> isOn(String feature, Caller caller) {
        Snapshot snapshot = current.get();
        FF4j ff4j = snapshot.ff4j();
        if (feature == null || feature.isBlank() || !ff4j.getFeatureStore().exist(feature)) {
            return Optional.empty();
        }
        Optional<Boolean> override = tenantOverride(ff4j, caller, feature);
        if (override.isPresent() && !override.get()) {
            return Optional.of(false);
        }
        if (override.isPresent()) {
            ff4j = snapshot.enabledTwin(ff4j, feature);
        }
        Set<String> outerRoles = callerRoles.roles.get();
        callerRoles.roles.set(caller == null ? Set.of() : caller.roles());
        try {
            return Optional.of(ff4j.check(feature, context(caller)));
        } catch (RuntimeException e) {
            log.debug("Flag strategy failed, the feature is off: feature={}, error={}", feature,
                    e.getClass().getSimpleName());
            return Optional.of(false);
        } finally {
            ff4j.removeCurrentContext();
            if (outerRoles == null) {
                callerRoles.roles.remove();
            } else {
                callerRoles.roles.set(outerRoles);
            }
        }
    }

    private static Optional<Boolean> tenantOverride(FF4j ff4j, Caller caller, String feature) {
        if (caller == null || caller.tenantId() == null) {
            return Optional.empty();
        }
        String name = TenantFlagProperty.name(caller.tenantId(), feature);
        if (!ff4j.getPropertiesStore().existProperty(name)) {
            return Optional.empty();
        }
        return TenantFlagProperty.parse(ff4j.getPropertiesStore().readProperty(name).asString());
    }

    /** The value of ff4j property {@code name} as a string; empty when the snapshot has none. */
    public Optional<String> property(String name) {
        FF4j ff4j = current.get().ff4j();
        if (name == null || name.isBlank() || !ff4j.getPropertiesStore().existProperty(name)) {
            return Optional.empty();
        }
        return Optional.ofNullable(ff4j.getPropertiesStore().readProperty(name).asString());
    }

    /**
     * The whole local state of one refresh: the ff4j holding the document, and, for each feature the document switches
     * off, a twin holding every feature at its real state with that one switched on. A tenant whose property turns such
     * a feature on asks its twin, so the feature's permissions and strategy still decide, an expression reads every
     * other feature as it is, and no shared store is ever written. Twins are built on the refreshing thread, one per
     * switched-off feature; a check only reads them.
     */
    private record Snapshot(FF4j ff4j, Map<String, FF4j> enabledTwins) {

        FF4j enabledTwin(FF4j own, String feature) {
            return enabledTwins.getOrDefault(feature, own);
        }
    }

    private Snapshot snapshot(Map<String, Feature> features, Map<String, String> propertyValues) {
        Map<String, FF4j> enabledTwins = new HashMap<>();
        for (Feature feature : features.values()) {
            if (!feature.isEnable()) {
                Map<String, Feature> twin = new LinkedHashMap<>(features);
                twin.put(feature.getUid(), new Feature(feature.getUid(), true, feature.getDescription(),
                        feature.getGroup(), feature.getPermissions(), feature.getFlippingStrategy()));
                enabledTwins.put(feature.getUid(), build(twin, Map.of()));
            }
        }
        return new Snapshot(build(features, propertyValues), Map.copyOf(enabledTwins));
    }

    private FF4j build(Map<String, Feature> features, Map<String, String> propertyValues) {
        Map<String, Property<?>> properties = new LinkedHashMap<>();
        propertyValues.forEach((name, value) -> properties.put(name, new PropertyString(name, value)));
        FF4j ff4j = new FF4j();
        ff4j.setFeatureStore(new InMemoryFeatureStore(features));
        ff4j.setPropertiesStore(new InMemoryPropertyStore(properties));
        ff4j.setAuthorizationsManager(callerRoles);
        // ff4j initialises lazily on first store access: do it here, on the refreshing thread.
        ff4j.getFeatureStore();
        ff4j.removeCurrentContext();
        return ff4j;
    }

    /**
     * The document's features as the engine runs them: ff4j's expression, server-filter and
     * office-hour strategies (deferred by {@link FlagDocument#parse}, or ff4j instances in a
     * document built in code) rebuilt as the kit's equivalents, and every strategy that cannot
     * run logged once.
     */
    private Map<String, Feature> localFeatures(FlagDocument document) {
        Map<String, Feature> local = new LinkedHashMap<>();
        HostName hostName = new HostName();
        for (Feature feature : document.features().values()) {
            FlippingStrategy strategy = feature.getFlippingStrategy();
            FlippingStrategy runnable = runnable(feature.getUid(), strategy, hostName);
            if (runnable instanceof FlagDocument.MissingStrategy missing
                    && missingStrategiesLogged.add(missing.className())) {
                log.warn("Flag strategy class not found, the feature falls back to enable: feature={}, strategy={}",
                        feature.getUid(), missing.className());
            }
            if (runnable instanceof FlagDocument.FailedStrategy failed
                    && failedStrategiesLogged.add(feature.getUid() + " " + failed.className())) {
                log.warn("Flag strategy not configurable, the feature is off: feature={}, strategy={}, error={}",
                        feature.getUid(), failed.className(), failed.error());
            }
            local.put(feature.getUid(), runnable == strategy ? feature : new Feature(feature.getUid(),
                    feature.isEnable(), feature.getDescription(), feature.getGroup(), feature.getPermissions(),
                    runnable));
        }
        return local;
    }

    private FlippingStrategy runnable(String uid, FlippingStrategy strategy, HostName hostName) {
        String type;
        Map<String, String> params;
        if (strategy instanceof FlagDocument.DeferredStrategy deferred) {
            type = deferred.className();
            params = deferred.getInitParams();
        } else if (strategy != null && FlagDocument.DEFERRED_TYPES.contains(strategy.getClass().getName())) {
            type = strategy.getClass().getName();
            params = strategy.getInitParams() == null ? Map.of() : strategy.getInitParams();
        } else {
            return strategy;
        }
        try {
            if (type.equals(ExpressionFlipStrategy.class.getName())) {
                return new LocalExpressionStrategy(params.get(ExpressionFlipStrategy.PARAM_EXPRESSION));
            }
            if (type.equals(ServerFilterStrategy.class.getName())) {
                return new LocalServerFilterStrategy(params.get(LocalServerFilterStrategy.PARAM_SERVERLIST),
                        hostName.get());
            }
            return new LocalOfficeHourStrategy(params, clock);
        } catch (RuntimeException e) {
            return new FlagDocument.FailedStrategy(type, e.getClass().getSimpleName());
        }
    }

    /** The local host name, asked at most once per {@link #replace} and only when a feature needs it. */
    private final class HostName {

        private boolean resolved;
        private String name;

        String get() {
            if (!resolved) {
                name = resolveLocalHostName();
                resolved = true;
            }
            return name;
        }
    }

    private String resolveLocalHostName() {
        try {
            String name = localHostName.get();
            hostNameFailureLogged.set(false);
            return name;
        } catch (RuntimeException e) {
            if (hostNameFailureLogged.compareAndSet(false, true)) {
                log.warn("Local host name not resolved, server-filter flags are off: error={}",
                        e.getClass().getSimpleName());
            }
            return null;
        }
    }

    private FlippingExecutionContext context(Caller caller) {
        FlippingExecutionContext context = new FlippingExecutionContext();
        if (caller != null) {
            context.putString(USER_ID, caller.userId());
            context.putString(ClientFilterStrategy.CLIENT_HOSTNAME, caller.userId());
            context.addValue(ROLES, caller.roles());
        }
        return context;
    }

    /**
     * ff4j's permission check, fed by the caller of the check running on this thread. The value is
     * set and cleared around each {@link #isOn} call: ff4j evaluates synchronously.
     */
    private static final class CallerRoles extends AbstractAuthorizationManager {

        private final ThreadLocal<Set<String>> roles = new ThreadLocal<>();

        @Override
        public String getCurrentUserName() {
            return null;
        }

        @Override
        public Set<String> getCurrentUserPermissions() {
            Set<String> current = roles.get();
            return current == null ? Set.of() : current;
        }

        @Override
        public Set<String> listAllPermissions() {
            return Set.of();
        }
    }
}
