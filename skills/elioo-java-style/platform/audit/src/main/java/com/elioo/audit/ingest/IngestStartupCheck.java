package com.elioo.audit.ingest;

import java.util.List;

import com.elioo.audit.RunMode;

/**
 * Refuses a service run that lists audit topics with messaging off (GUIDE §17): no listener would
 * start, and the topics would look consumed while nothing is. A one-shot run mode never consumes, so
 * it is not checked.
 */
public final class IngestStartupCheck {

    /**
     * @param topics           {@code elioo.audit.topics}; blank entries do not count
     * @param messagingEnabled {@code elioo.messaging.enabled}
     * @param mode             this start's run mode
     */
    public IngestStartupCheck(List<String> topics, boolean messagingEnabled, RunMode mode) {
        boolean listed = topics.stream().anyMatch(topic -> !topic.isBlank());
        if (listed && !messagingEnabled && !mode.oneShot()) {
            throw new IllegalStateException("elioo.audit.topics (AUDIT_TOPICS) lists audit topics, but"
                    + " elioo.messaging.enabled (MESSAGING_ENABLED) is false: no listener would start and nothing"
                    + " would be consumed. Set MESSAGING_ENABLED=true, or leave AUDIT_TOPICS empty.");
        }
    }
}
