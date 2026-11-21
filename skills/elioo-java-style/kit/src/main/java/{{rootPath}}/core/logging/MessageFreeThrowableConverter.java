package {{root}}.core.logging;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import ch.qos.logback.classic.pattern.ThrowableHandlingConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.core.CoreConstants;

/**
 * Prints a stack trace without any exception message (GUIDE §7, decided: D17): class names and
 * frames for the exception, its causes and its suppressed exceptions. A message can carry a row's
 * values ({@code Key (mobile)=(...)}) or a user's input; the class, the line and the trace id are
 * enough to find the cause. Used by every appender: {@code %mfEx} in patterns, and the JSON
 * encoder's {@code throwableConverter}.
 */
public class MessageFreeThrowableConverter extends ThrowableHandlingConverter {

    private static final String LINE = CoreConstants.LINE_SEPARATOR;

    @Override
    public String convert(ILoggingEvent event) {
        IThrowableProxy proxy = event.getThrowableProxy();
        if (proxy == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        append(out, proxy, "", Collections.newSetFromMap(new IdentityHashMap<>()));
        return out.toString();
    }

    private static void append(StringBuilder out, IThrowableProxy proxy, String prefix, Set<IThrowableProxy> seen) {
        if (!seen.add(proxy)) {
            out.append(prefix).append("[circular reference: ").append(proxy.getClassName()).append(']').append(LINE);
            return;
        }
        out.append(prefix).append(proxy.getClassName()).append(LINE);
        StackTraceElementProxy[] frames = proxy.getStackTraceElementProxyArray();
        int shown = frames.length - Math.max(proxy.getCommonFrames(), 0);
        for (int i = 0; i < shown; i++) {
            out.append("\tat ").append(frames[i].getStackTraceElement()).append(LINE);
        }
        if (proxy.getCommonFrames() > 0) {
            out.append("\t... ").append(proxy.getCommonFrames()).append(" common frames omitted").append(LINE);
        }
        IThrowableProxy[] suppressed = proxy.getSuppressed();
        if (suppressed != null) {
            for (IThrowableProxy each : suppressed) {
                append(out, each, "Suppressed: ", seen);
            }
        }
        if (proxy.getCause() != null) {
            append(out, proxy.getCause(), "Caused by: ", seen);
        }
    }
}
