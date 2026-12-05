package com.elioo.appointment.core.messaging;

import java.util.Objects;

import org.springframework.beans.factory.SmartInitializingSingleton;

import lombok.extern.slf4j.Slf4j;

/**
 * Says once at start-up that this service's messaging is off ({@code elioo.messaging.enabled=false},
 * {@code MESSAGING_ENABLED}'s default; P50, GUIDE §16). Off, a publisher's outbox keeps filling and
 * nothing is sent, and no backlog gauge exists to show it, so an environment that forgot the switch
 * would otherwise be silent until a consumer missed the events. With messaging on it says nothing.
 */
@Slf4j
public final class MessagingOffWarning implements SmartInitializingSingleton {

    private final MessagingProperties properties;

    public MessagingOffWarning(MessagingProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (properties.enabled()) {
            return;
        }
        if (properties.relay().enabled()) {
            log.warn("Messaging is off (elioo.messaging.enabled=false): outbox rows are kept, nothing is sent"
                    + " to Kafka and no listener starts until MESSAGING_ENABLED=true");
        } else {
            log.warn("Messaging is off (elioo.messaging.enabled=false): no listener starts until"
                    + " MESSAGING_ENABLED=true");
        }
    }
}
