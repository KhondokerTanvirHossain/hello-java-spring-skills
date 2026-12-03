package com.elioo.flags.audit;

/** Who a change came from: a signed-in person, a service's registration, or the server itself. */
public enum ActorType {
    USER,
    REGISTRATION,
    SYSTEM
}
