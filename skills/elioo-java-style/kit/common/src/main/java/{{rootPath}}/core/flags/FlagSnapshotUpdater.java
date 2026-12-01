package {{root}}.core.flags;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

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
 *       error code (an HTTP status, or the failure's class), never a URL, a message or a body; one
 *       INFO when it recovers; no line per failed attempt.</li>
 *   <li>A changed flag logs one INFO line: name, old value, new value. A feature's value is
 *       {@code on} or {@code off}, with its strategy's class when it has one (never the strategy's
 *       parameters: a whitelist names users); a property's is its value; {@code none} is a flag that
 *       does not exist. The first snapshot logs one summary line instead.</li>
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
    private Map<String, String> lastValues;
    private boolean failing;

    public FlagSnapshotUpdater(FlagEngine engine) {
        this.engine = engine;
    }

    /** A fetch answered: {@code document} becomes the snapshot, whatever it holds. */
    public synchronized void succeeded(FlagDocument document) {
        Map<String, String> values = values(document);
        engine.replace(document);
        if (failing) {
            failing = false;
            log.info("Flag refresh recovered: features={}, properties={}", document.features().size(),
                    document.properties().size());
        }
        if (lastValues == null) {
            log.info("Flags loaded: features={}, properties={}", document.features().size(),
                    document.properties().size());
        } else {
            logChanges(lastValues, values);
        }
        lastValues = values;
    }

    /** A fetch failed: the snapshot stays; only the first failure of a run logs. */
    public synchronized void failed(Throwable error) {
        String code = errorCode(error);
        if (failing) {
            log.debug("Flag refresh still failing, keeping the last flags: error={}", code);
            return;
        }
        failing = true;
        log.warn("Flag refresh failing, keeping the last flags: error={}", code);
    }

    /**
     * A refresh that failed with a code only (an HTTP status, a timeout): no message from the
     * server, no URL and no cause, so nothing the server sent can reach a log line.
     */
    public static final class FetchFailure extends RuntimeException {

        private static final long serialVersionUID = 1L;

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

    private static Map<String, String> values(FlagDocument document) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Feature feature : document.features().values()) {
            values.put(feature.getUid(), featureValue(feature));
        }
        document.properties().forEach((name, value) -> values.put(name, String.valueOf(value)));
        return values;
    }

    private static String featureValue(Feature feature) {
        String state = feature.isEnable() ? "on" : "off";
        FlippingStrategy strategy = feature.getFlippingStrategy();
        if (strategy == null) {
            return state;
        }
        String type = strategy instanceof FlagDocument.Placeholder placeholder
                ? placeholder.className()
                : strategy.getClass().getName();
        return state + " (" + type.substring(type.lastIndexOf('.') + 1) + ")";
    }

    private static void logChanges(Map<String, String> before, Map<String, String> after) {
        after.forEach((name, value) -> {
            String old = before.getOrDefault(name, NONE);
            if (!Objects.equals(old, value)) {
                log.info("Flag changed: flag={}, {} -> {}", shown(name), shown(old), shown(value));
            }
        });
        before.forEach((name, value) -> {
            if (!after.containsKey(name)) {
                log.info("Flag changed: flag={}, {} -> {}", shown(name), shown(value), NONE);
            }
        });
    }

    /** A name or value from the server as a log line may show it: no line breaks, at most 64 characters. */
    private static String shown(String text) {
        StringBuilder shown = new StringBuilder(Math.min(text.length(), LOGGED_LENGTH));
        for (int i = 0; i < text.length() && i < LOGGED_LENGTH; i++) {
            char c = text.charAt(i);
            shown.append(Character.isISOControl(c) ? '_' : c);
        }
        return text.length() > LOGGED_LENGTH ? shown + "..." : shown.toString();
    }
}
