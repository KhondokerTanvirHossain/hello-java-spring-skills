package com.elioo.appointment.core.audit;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks the one {@code UUID} component of an audit view record that names the data subject (the
 * patient's id for an appointment; the entity's own id for a patient). The event carries it as
 * {@code subjectId}, so everything about one subject is one search across services.
 */
@Target(ElementType.RECORD_COMPONENT)
@Retention(RetentionPolicy.RUNTIME)
public @interface AuditSubject {
}
