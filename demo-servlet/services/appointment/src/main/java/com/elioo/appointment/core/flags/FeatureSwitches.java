package com.elioo.appointment.core.flags;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;

/**
 * Switches (P41, spec §5.1): one port, several plain beans behind it, and a string flag naming the
 * bean each call goes to. Declared once in the slice's config class:
 *
 * <pre>{@code
 * return switches.choose("appointment.cancellation", CancellationPolicy.class,
 *                        Map.of("refund", refund, "plain", plain), "refund");
 * }</pre>
 *
 * <p>The flag is {@code <service>.<name>} (an ff4j property). It is read on every call of a port
 * method, an in-memory lookup, so a change takes effect on the next call. A missing flag goes to
 * the default; so does a value that names no variant, logged once per distinct value. Switches are
 * global: the value does not depend on the caller. A reactive port's method returns its
 * {@code Mono} or {@code Flux} from the chosen bean; the choice is made when the method is called,
 * without blocking.
 *
 * <p>{@code toString}, {@code equals} and {@code hashCode} answer for the proxy itself and never
 * read the flag.
 */
@Slf4j
public final class FeatureSwitches {

    /** Unknown values remembered for the once-only WARN; past this the memory starts again. */
    static final int REMEMBERED_BAD_VALUES = 64;


    private final Client client;
    private final String service;
    private final Set<String> warnedBadValues = ConcurrentHashMap.newKeySet();
    private final Map<String, FlagRegistration.Switch> registered = new ConcurrentHashMap<>();

    public FeatureSwitches(Client client, String service) {
        if (client == null || service == null || service.isBlank()) {
            throw new IllegalArgumentException("FeatureSwitches needs an OpenFeature client and the service name");
        }
        this.client = client;
        this.service = service;
    }

    /**
     * A {@code port} whose every call goes to the variant named by flag {@code <service>.<name>},
     * or to {@code defaultVariant} when the flag is missing or names no variant.
     *
     * @throws IllegalArgumentException when {@code port} is not a public interface, a variant does
     *                                  not implement it, or {@code defaultVariant} is not a variant
     */
    public <T> T choose(String name, Class<T> port, Map<String, T> variants, String defaultVariant) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("A switch has a name");
        }
        if (port == null || !port.isInterface() || !Modifier.isPublic(port.getModifiers()) && !samePackage(port)) {
            throw new IllegalArgumentException("Switch " + name + ": the port must be a public interface, was " + port);
        }
        if (variants == null || defaultVariant == null || !variants.containsKey(defaultVariant)) {
            throw new IllegalArgumentException("Switch " + name + ": the default '" + defaultVariant
                    + "' is not one of the variants " + (variants == null ? "{}" : variants.keySet()));
        }
        variants.forEach((variant, bean) -> {
            if (!port.isInstance(bean)) {
                throw new IllegalArgumentException("Switch " + name + ": variant '" + variant + "' is not a "
                        + port.getSimpleName());
            }
        });
        Switch<T> handler = new Switch<>(service + "." + name, port, Map.copyOf(variants), defaultVariant);
        registered.put(handler.flag, new FlagRegistration.Switch(handler.flag, List.copyOf(variants.keySet()),
                defaultVariant));
        return port.cast(Proxy.newProxyInstance(port.getClassLoader(), new Class<?>[] {port}, handler));
    }

    /** Every switch {@link #choose} made so far, by full name, for the registration (P47). */
    public List<FlagRegistration.Switch> registered() {
        return registered.values().stream().sorted(Comparator.comparing(FlagRegistration.Switch::name)).toList();
    }

    /** How many unknown values are remembered now (bounded by {@link #REMEMBERED_BAD_VALUES}). */
    int rememberedBadValues() {
        return warnedBadValues.size();
    }

    private static boolean samePackage(Class<?> port) {
        return port.getPackageName().equals(FeatureSwitches.class.getPackageName());
    }

    private void warnOnce(String flag, String value, String defaultVariant) {
        if (warnedBadValues.size() >= REMEMBERED_BAD_VALUES) {
            warnedBadValues.clear();
        }
        if (warnedBadValues.add(flag + '\u0000' + value)) {
            log.warn("Switch value names no variant, using the default: flag={}, value={}, default={}", flag,
                    FlagSnapshotUpdater.shown(value), defaultVariant);
        }
    }

    /** Resolves the variant on every call of a port method; answers Object's methods itself. */
    private final class Switch<T> implements InvocationHandler {

        private final String flag;
        private final Class<T> port;
        private final Map<String, T> variants;
        private final String defaultVariant;

        Switch(String flag, Class<T> port, Map<String, T> variants, String defaultVariant) {
            this.flag = flag;
            this.port = port;
            this.variants = variants;
            this.defaultVariant = defaultVariant;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return objectMethod(proxy, method, args);
            }
            try {
                return method.invoke(current(), args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }

        private T current() {
            String value = client.getStringValue(flag, defaultVariant);
            T chosen = value == null ? null : variants.get(value);
            if (chosen != null) {
                return chosen;
            }
            warnOnce(flag, String.valueOf(value), defaultVariant);
            return variants.get(defaultVariant);
        }

        private Object objectMethod(Object proxy, Method method, Object[] args) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> "FeatureSwitch[" + flag + "] " + port.getSimpleName();
            };
        }
    }
}
