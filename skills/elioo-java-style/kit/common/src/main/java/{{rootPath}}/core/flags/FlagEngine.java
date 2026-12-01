package {{root}}.core.flags;

import java.time.Clock;
import java.time.ZonedDateTime;
import java.util.GregorianCalendar;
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
import org.ff4j.strategy.time.OfficeHourStrategy;
import org.ff4j.utils.IOUtil;

import {{root}}.core.security.Caller;

import lombok.extern.slf4j.Slf4j;

/**
 * The service's local ff4j instance (P41, spec §5.2): every flag check asks it, so the rules are
 * ff4j's own and no check does I/O. A refresh builds a new {@link FF4j} on ff4j's in-memory
 * feature and property stores and swaps it in whole; a check reads the reference once and
 * finishes on the instance it read, with no lock.
 *
 * <p>The caller goes into ff4j's {@link FlippingExecutionContext}: {@code userId}, {@code roles},
 * and the id again under {@code clientHostName}, the key ff4j's whitelist and blacklist strategies
 * match. Office hours read "now" from the service's {@link Clock}. A feature's permissions are
 * checked against the caller's roles through an ff4j {@code AuthorizationsManager}; an anonymous
 * caller has no roles, so a feature with permissions is off for it.
 *
 * <p>Two ff4j strategies are swapped at load time for kit equivalents of the same semantics:
 * the expression strategy ({@link LocalExpressionStrategy}: ff4j's keeps static, unsynchronised
 * state) and the server filter ({@link LocalServerFilterStrategy}: ff4j's looks up the host name on
 * every check). The local host name is resolved once per {@link #replace}.
 *
 * <p>A strategy that fails while evaluating (a whitelist asked about an anonymous caller, for one)
 * makes the feature off: a flag only ever narrows.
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
    private final AtomicBoolean hostNameFailureLogged = new AtomicBoolean();
    private final AtomicReference<FF4j> current;

    public FlagEngine(Clock clock) {
        this(clock, IOUtil::resolveHostName);
    }

    /** {@code localHostName} is asked at most once per {@link #replace}, never during a check. */
    FlagEngine(Clock clock, Supplier<String> localHostName) {
        this.clock = clock;
        this.localHostName = localHostName;
        this.current = new AtomicReference<>(build(FlagDocument.empty()));
    }

    /** Swaps the whole local ff4j for one holding {@code document}; called by the refresher only. */
    public void replace(FlagDocument document) {
        FF4j next = build(document);
        logMissingStrategies(document);
        current.set(next);
        log.debug("Flags replaced: features={}, properties={}", document.features().size(),
                document.properties().size());
    }

    /**
     * Whether {@code feature} is on for {@code caller} ({@code null} = anonymous); empty when the
     * snapshot has no such feature, so the caller's own default applies.
     */
    public Optional<Boolean> isOn(String feature, Caller caller) {
        FF4j ff4j = current.get();
        if (feature == null || feature.isBlank() || !ff4j.getFeatureStore().exist(feature)) {
            return Optional.empty();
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

    /** The value of ff4j property {@code name} as a string; empty when the snapshot has none. */
    public Optional<String> property(String name) {
        FF4j ff4j = current.get();
        if (name == null || name.isBlank() || !ff4j.getPropertiesStore().existProperty(name)) {
            return Optional.empty();
        }
        return Optional.ofNullable(ff4j.getPropertiesStore().readProperty(name).asString());
    }

    private FF4j build(FlagDocument document) {
        Map<String, Property<?>> properties = new LinkedHashMap<>();
        document.properties().forEach((name, value) -> properties.put(name, new PropertyString(name, value)));
        FF4j ff4j = new FF4j();
        ff4j.setFeatureStore(new InMemoryFeatureStore(withLocalStrategies(document.features())));
        ff4j.setPropertiesStore(new InMemoryPropertyStore(properties));
        ff4j.setAuthorizationsManager(callerRoles);
        // ff4j initialises lazily on first store access: do it here, on the refreshing thread.
        ff4j.getFeatureStore();
        ff4j.removeCurrentContext();
        return ff4j;
    }

    /**
     * Swaps the two ff4j strategies that are unsafe on the request path for the kit's equivalents
     * of the same semantics: the expression strategy (static shared state) and the server filter
     * (host-name lookup per check). The host name is resolved here, once, and only if needed.
     */
    private Map<String, Feature> withLocalStrategies(Map<String, Feature> features) {
        Map<String, Feature> local = new LinkedHashMap<>();
        boolean hostNameResolved = false;
        String hostName = null;
        for (Feature feature : features.values()) {
            FlippingStrategy strategy = feature.getFlippingStrategy();
            FlippingStrategy replacement = null;
            if (strategy != null && strategy.getClass() == ExpressionFlipStrategy.class) {
                replacement = new LocalExpressionStrategy(
                        strategy.getInitParams().get(ExpressionFlipStrategy.PARAM_EXPRESSION));
            } else if (strategy != null && strategy.getClass() == ServerFilterStrategy.class) {
                if (!hostNameResolved) {
                    hostName = resolveLocalHostName();
                    hostNameResolved = true;
                }
                replacement = new LocalServerFilterStrategy(
                        strategy.getInitParams().get(LocalServerFilterStrategy.PARAM_SERVERLIST), hostName);
            }
            local.put(feature.getUid(), replacement == null ? feature : new Feature(feature.getUid(),
                    feature.isEnable(), feature.getDescription(), feature.getGroup(), feature.getPermissions(),
                    replacement));
        }
        return local;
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

    private void logMissingStrategies(FlagDocument document) {
        for (Feature feature : document.features().values()) {
            if (feature.getFlippingStrategy() instanceof FlagDocument.MissingStrategy missing
                    && missingStrategiesLogged.add(missing.className())) {
                log.warn("Flag strategy class not available, the feature falls back to enable: feature={}, strategy={}",
                        feature.getUid(), missing.className());
            }
        }
    }

    private FlippingExecutionContext context(Caller caller) {
        FlippingExecutionContext context = new FlippingExecutionContext();
        context.addValue(OfficeHourStrategy.OVERRIDE_DATE, GregorianCalendar.from(ZonedDateTime.now(clock)));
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
