package com.elioo.appointment.core.flags;

import java.util.Locale;

import com.elioo.appointment.core.security.Caller;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.Reason;

/**
 * The route decision both stacks' gates apply (P41, spec §4). Default on: a route with no flag
 * answers normally, so an empty or unreachable ff4j never takes an API down; only an existing flag
 * switches a released route off. An {@code @Unreleased} route stays off until its flag exists and
 * is on for the caller.
 *
 * <table>
 *   <caption>The decision</caption>
 *   <tr><th>flag</th><th>released</th><th>{@code @Unreleased}</th></tr>
 *   <tr><td>none</td><td>{@link RouteDecision#ALLOW}</td><td>{@link RouteDecision#UNRELEASED}</td></tr>
 *   <tr><td>on</td><td>{@link RouteDecision#ALLOW}</td><td>{@link RouteDecision#ALLOW}</td></tr>
 *   <tr><td>off</td><td>{@link RouteDecision#DISABLED}</td><td>{@link RouteDecision#UNRELEASED}</td></tr>
 * </table>
 *
 * <p>"On" is for this caller: ff4j's strategies and permissions see the caller's id and roles. A
 * flag only narrows: the security chain has already decided who may call the route at all.
 */
public final class RouteGateRule {

    /** Prefix of every route flag. */
    public static final String PREFIX = "route.";

    private RouteGateRule() {}

    /** The route's flag: {@code route.<METHOD>.<pattern>}, e.g. {@code route.POST./api/v1/meds/patient/appointments}. */
    public static String routeFlag(String method, String pattern) {
        return PREFIX + method.toUpperCase(Locale.ROOT) + "." + pattern;
    }

    /**
     * The pattern with every capture written {@code {}}: {@code {name}}, {@code {name:regex}} and
     * {@code {*name}} alike. Two patterns of one shape differ only in their variables, so they
     * compete for the same requests: {@code /x/{id}} and {@code /x/{key}} are one route to a client.
     */
    public static String patternShape(String pattern) {
        StringBuilder shaped = new StringBuilder(pattern.length());
        int depth = 0;
        for (char c : pattern.toCharArray()) {
            if (c == '{') {
                if (depth++ == 0) {
                    shaped.append("{}");
                }
            } else if (c == '}') {
                depth = Math.max(0, depth - 1);
            } else if (depth == 0) {
                shaped.append(c);
            }
        }
        return shaped.toString();
    }

    /**
     * The decision for {@code flag} and {@code caller} ({@code null} = anonymous). A flag the
     * provider has no value for (not found, any evaluation error, or a client with no provider
     * behind it, which answers its default) counts as no flag.
     */
    public static RouteDecision decide(Client client, String flag, boolean unreleased, Caller caller) {
        FlagEvaluationDetails<Boolean> details = client.getBooleanDetails(flag, Boolean.FALSE,
                Ff4jFlagProvider.contextOf(caller));
        // Reason DEFAULT reads as "no flag" only because Ff4jFlagProvider never answers DEFAULT.
        boolean noFlag = details.getErrorCode() != null || Reason.DEFAULT.name().equals(details.getReason());
        if (noFlag) {
            return unreleased ? RouteDecision.UNRELEASED : RouteDecision.ALLOW;
        }
        if (Boolean.TRUE.equals(details.getValue())) {
            return RouteDecision.ALLOW;
        }
        return unreleased ? RouteDecision.UNRELEASED : RouteDecision.DISABLED;
    }
}
