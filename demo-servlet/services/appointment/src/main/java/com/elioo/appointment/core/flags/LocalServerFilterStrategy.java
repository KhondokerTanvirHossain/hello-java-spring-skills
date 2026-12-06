package com.elioo.appointment.core.flags;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

import org.ff4j.core.FeatureStore;
import org.ff4j.core.FlippingExecutionContext;
import org.ff4j.core.FlippingStrategy;
import org.ff4j.strategy.ServerFilterStrategy;

/**
 * ff4j 3.0.0's {@link ServerFilterStrategy}, with the same semantics and no I/O when it runs
 * (P41). ff4j's class resolves the local host name on every evaluation that has no
 * {@code serverHostName} in its context, a possible DNS lookup on the request path; this one is
 * given the name {@link FlagEngine} resolved once, when the snapshot was loaded, and only compares
 * strings.
 *
 * <p>As in ff4j's {@code init}: {@code grantedServers} is split on commas without trimming; a
 * {@code serverHostName} in the execution context is matched instead of the local name. A local
 * name that could not be resolved matches nothing, as ff4j's failing lookup answers off.
 */
final class LocalServerFilterStrategy implements FlippingStrategy {

    static final String PARAM_SERVERLIST = "grantedServers";

    private static final long serialVersionUID = 1L;

    private final String rawServerList;
    private final Set<String> grantedServers;
    private final String localHostName;

    LocalServerFilterStrategy(String rawServerList, String localHostName) {
        if (rawServerList == null) {
            throw new IllegalArgumentException("Parameter 'grantedServers' is required for this FlippingStrategy");
        }
        this.rawServerList = rawServerList;
        this.grantedServers = Set.copyOf(Arrays.asList(rawServerList.split(",")));
        this.localHostName = localHostName;
    }

    @Override
    public void init(String featureName, Map<String, String> initParam) {
        // built whole by its constructor: nothing changes after that
    }

    @Override
    public Map<String, String> getInitParams() {
        return Map.of(PARAM_SERVERLIST, rawServerList);
    }

    @Override
    public boolean evaluate(String featureName, FeatureStore store, FlippingExecutionContext context) {
        if (context != null && context.containsKey(ServerFilterStrategy.SERVER_HOSTNAME)) {
            return grantedServers.contains(context.getString(ServerFilterStrategy.SERVER_HOSTNAME));
        }
        return localHostName != null && grantedServers.contains(localHostName);
    }
}
