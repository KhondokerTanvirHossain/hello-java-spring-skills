package com.elioo.appointment.core.audit;

/** Who acted: a signed-in user, a job of the service, or the audit console's own auditor. */
public enum AuditActorType {
    USER, SYSTEM, AUDITOR
}
