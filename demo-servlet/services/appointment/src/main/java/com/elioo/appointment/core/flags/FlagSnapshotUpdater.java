package com.elioo.appointment.core.flags;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.ff4j.core.Feature;
import org.ff4j.core.FlippingStrategy;

import lombok.extern.slf4j.Slf4j;

/**
 * Where every refresh ends, on both stacks (P41, spec §5.2): it swaps the snapshot and owns the
 * logging rules, so the per-stack refreshers only fetch.
 *
 * <ul>
 *   <li>A successful fetch replaces the snapshot, even when it is empty: deleting a flag takes
 *       effect.</li>
 *   <li>A failed fetch keeps the last snapshot. One WARN when refreshing starts failing, with an
 *       error code (an HTTP status, {@code TIMEOUT}, {@code BODY_TOO_LARGE}, or the failure's
 *       class), never a URL, a message or a body; one INFO when it recovers; no line per failed
 *       attempt.</li>
 *   <li>A fetch whose properties failed but whose group answered ({@link #switchOffsOnly}) applies
 *       only the features the group switched off, with the last properties: a properties answer the
 *       server cannot give (over the cap, too slow) never also freezes a kill switch. Nothing is
 *       switched on, added or removed: a feature switched on may come with tenant overrides that
 *       keep it off for a tenant, and those are in the properties that failed. It is still a
 *       failure (the WARN, the counter). Before any properties have loaded it is a plain failure:
 *       the group alone is never the first snapshot.</li>
 *   <li>With {@link FlagRefreshMetrics}, every failure counts on {@code elioo.flags.refresh.failures}
 *       and only a whole fetch resets {@code elioo.flags.refresh.age} (F96).</li>
 *   <li>A changed flag logs one INFO line: name, old value, new value. A feature's value is
 *       {@code on} or {@code off}, with its strategy's class when it has one; a change to the
 *       strategy's parameters or the feature's permissions shows as a marker
 *       ({@code params changed}, {@code permissions changed}), never the values: a whitelist names
 *       users. A property's value is its value; {@code none} is a flag that does not exist. The
 *       first snapshot logs one summary line instead.</li>
 *   <li>The service's group missing on the server (read as no features) logs one INFO line when it
 *       starts, not on every fetch.</li>
 * </ul>
 *
 * Called by one refresher thread at a time, never on a request thread; the request path reads only
 * {@link FlagEngine}.
 */
@Slf4j
public class FlagSnapshotUpdater {

    /** Longest name or value a log line shows; the rest is cut. */
    private static final int LOGGED_LENGTH = 64;
    private static final String NONE = "none";

    private final FlagEngine engine;
    private final FlagRefreshMetrics metrics;
    private Map<String, FeatureValue> lastFeatures;
    private Map<String, String> lastProperties;
    private FlagDocument lastDocument;
    private boolean failing;
    private boolean groupAbsent;

    /** An updater without meters: the disabled mode's, which never fetches. */
    public FlagSnapshotUpdater(FlagEngine engine) {
        this(engine, null);
    }

    /**
     * @param engine  the snapshot it replaces
     * @param metrics the refresh meters; null for none
     */
    public FlagSnapshotUpdater(FlagEngine engine, FlagRefreshMetrics metrics) {
        this.engine = engine;
        this.metrics = metrics;
    }

    /** A fetch answered: {@code document} becomes the snapshot, whatever it holds. */
    public synchronized void succeeded(FlagDocument document) {
        engine.replace(document);
        if (failing) {
            failing = false;
            log.info("Flag refresh recovered: features={}, properties={}", document.features().size(),
                    document.properties().size());
        }
        remember(document);
        if (metrics != null) {
            metrics.succeeded();
        }
    }

    /**
     * The properties call failed with {@code propertiesError}, the group answered {@code fetched}
     * (its properties are ignored): of the group's features, only those switched off replace the
     * snapshot's (a kill switch lands); the rest of the snapshot, the properties included, stays.
     * Nothing is switched on, added or removed with old properties: a tenant override that narrows
     * a newly enabled feature would be missing. The failure is reported as {@link #failed} reports
     * it. Before any properties have loaded, it is only that failure. Never call it for the group's
     * 404: with the properties failing too, a 404 is as likely a wrong base URL as an empty group.
     */
    public synchronized void switchOffsOnly(FlagDocument fetched, Throwable propertiesError) {
        if (lastDocument != null) {
            Map<String, Feature> features = new LinkedHashMap<>(lastDocument.features());
            fetched.features().forEach((uid, feature) -> {
                if (!feature.isEnable() && features.containsKey(uid)) {
                    features.put(uid, feature);
                }
            });
            FlagDocument document = new FlagDocument(features, lastDocument.properties());
            engine.replace(document);
            remember(document);
        }
        report(propertiesError);
    }

    /**
     * Whether the server has the service's group. A missing group is read as no features (ff4j
     * answers 404 once a group's last feature is deleted). It logs one INFO line each time the group
     * goes missing, not on every fetch that finds it missing; never the server's answer.
     */
    public synchronized void groupFound(String group, boolean found) {
        if (!found && !groupAbsent) {
            log.info("Flag group not on the server, read as no features: group={}", shown(group));
        }
        groupAbsent = !found;
    }

    /** A fetch failed: the snapshot stays; only the first failure of a run logs. */
    public synchronized void failed(Throwable error) {
        report(error);
    }

    /** Logs the snapshot's changes against the last one and keeps it as the last. */
    private void remember(FlagDocument document) {
        Map<String, FeatureValue> features = new LinkedHashMap<>();
        document.features().values().forEach(feature -> features.put(feature.getUid(), FeatureValue.of(feature)));
        Map<String, String> properties = new LinkedHashMap<>();
        document.properties().forEach((name, value) -> properties.put(name, String.valueOf(value)));
        if (lastFeatures == null) {
            log.info("Flags loaded: features={}, properties={}", features.size(), properties.size());
        } else {
            logFeatureChanges(lastFeatures, features);
            logPropertyChanges(lastProperties, properties);
        }
        lastFeatures = features;
        lastProperties = properties;
        lastDocument = document;
    }

    /** Counts a failure and logs the first of a run. */
    private void report(Throwable error) {
        String code = errorCode(error);
        if (metrics != null) {
            metrics.failed(code);
        }
        if (failing) {
            log.debug("Flag refresh still failing, keeping the last flags: error={}", code);
            return;
        }
        failing = true;
        log.warn("Flag refresh failing, keeping the last flags: error={}", code);
    }

    /**
     * A refresh that failed with a code only (an HTTP status, a timeout, a body over the cap): no
     * message from the server, no URL and no cause, so nothing the server sent can reach a log line.
     */
    public static final class FetchFailure extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** The answer was larger than {@link FlagDocument#MAX_BODY_BYTES}. */
        public static final String BODY_TOO_LARGE = "BODY_TOO_LARGE";

        /** The call outlived its deadline. */
        public static final String TIMEOUT = "TIMEOUT";

        private final String code;

        public FetchFailure(String code) {
            super(code, null, false, false);
            this.code = code;
        }

        /** The error code, such as {@code HTTP_503}. */
        public String code() {
            return code;
        }

        /** The failure for an HTTP status: {@code HTTP_<status>}. */
        public static FetchFailure status(int status) {
            return new FetchFailure("HTTP_" + status);
        }
    }

    /**
     * The code a WARN shows: a {@link FetchFailure}'s own, else the class of the root cause. Never a
     * message: a parser's quotes the body, a client's names the URL.
     */
    static String errorCode(Throwable error) {
        if (error instanceof FetchFailure failure) {
            return failure.code();
        }
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName();
    }

    /**
     * What a change line may say about a feature. The parameters and permissions are compared, never
     * logged.
     */
    private record FeatureValue(boolean on, String strategy, Map<String, String> params, Set<String> permissions) {

        static FeatureValue of(Feature feature) {
            FlippingStrategy strategy = feature.getFlippingStrategy();
            String type = null;
            Map<String, String> params = Map.of();
            if (strategy != null) {
                type = strategy instanceof FlagDocument.Placeholder placeholder
                        ? placeholder.className()
                        : strategy.getClass().getName();
                type = type.substring(type.lastIndexOf('.') + 1);
                params = strategy.getInitParams() == null ? Map.of() : Map.copyOf(withoutNulls(strategy.getInitParams()));
            }
            Set<String> permissions = feature.getPermissions() == null ? Set.of() : Set.copyOf(feature.getPermissions());
            return new FeatureValue(feature.isEnable(), type, params, permissions);
        }

        String shown(List<String> markers) {
            List<String> details = new ArrayList<>();
            if (strategy != null) {
                details.add(strategy);
            }
            details.addAll(markers);
            return (on ? "on" : "off") + (details.isEmpty() ? "" : " (" + String.join(", ", details) + ")");
        }

        private static Map<String, String> withoutNulls(Map<String, String> params) {
            Map<String, String> copy = new LinkedHashMap<>();
            params.forEach((key, value) -> {
                if (key != null && value != null) {
                    copy.put(key, value);
                }
            });
            return copy;
        }
    }

    private static void logFeatureChanges(Map<String, FeatureValue> before, Map<String, FeatureValue> after) {
        after.forEach((name, value) -> {
            FeatureValue old = before.get(name);
            String oldShown = old == null ? NONE : old.shown(List.of());
            String newShown = value.shown(List.of());
            if (old != null && oldShown.equals(newShown)) {
                List<String> markers = new ArrayList<>();
                if (!Objects.equals(old.params(), value.params())) {
                    markers.add("params changed");
                }
                if (!Objects.equals(old.permissions(), value.permissions())) {
                    markers.add("permissions changed");
                }
                if (markers.isEmpty()) {
                    return;
                }
                newShown = value.shown(markers);
            }
            logChange(name, oldShown, newShown);
        });
        before.forEach((name, value) -> {
            if (!after.containsKey(name)) {
                logChange(name, value.shown(List.of()), NONE);
            }
        });
    }

    private static void logPropertyChanges(Map<String, String> before, Map<String, String> after) {
        after.forEach((name, value) -> {
            String old = before.getOrDefault(name, NONE);
            if (!before.containsKey(name) || !Objects.equals(old, value)) {
                logChange(name, old, value);
            }
        });
        before.forEach((name, value) -> {
            if (!after.containsKey(name)) {
                logChange(name, value, NONE);
            }
        });
    }

    private static void logChange(String name, String old, String value) {
        log.info("Flag changed: flag={}, {} -> {}", shown(name), shown(old), shown(value));
    }

    /**
     * A name or value from the server as a log line may show it: every control character (line
     * breaks included) written {@code _}, at most 64 characters, so it can never forge a line.
     */
    static String shown(String text) {
        StringBuilder shown = new StringBuilder(Math.min(text.length(), LOGGED_LENGTH));
        for (int i = 0; i < text.length() && i < LOGGED_LENGTH; i++) {
            char c = text.charAt(i);
            shown.append(Character.isISOControl(c) ? '_' : c);
        }
        return text.length() > LOGGED_LENGTH ? shown + "..." : shown.toString();
    }
}
