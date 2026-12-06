package com.elioo.appointment.core.audit;

import java.util.List;

import com.elioo.appointment.core.security.Caller;

/**
 * The actor of an audited action.
 *
 * @param id    the caller's subject, or {@code system:<job>}
 * @param type  user or system
 * @param roles the caller's roles, sorted; empty for a job
 */
public record AuditActor(String id, AuditActorType type, List<String> roles) {

    public AuditActor {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("An audit actor has an id");
        }
        if (type == null) {
            throw new IllegalArgumentException("An audit actor has a type");
        }
        roles = roles == null ? List.of() : List.copyOf(roles);
    }

    public static AuditActor of(Caller caller) {
        return new AuditActor(caller.userId(), AuditActorType.USER, caller.roles().stream().sorted().toList());
    }

    public static AuditActor system(String job) {
        return new AuditActor("system:" + job, AuditActorType.SYSTEM, List.of());
    }
}
