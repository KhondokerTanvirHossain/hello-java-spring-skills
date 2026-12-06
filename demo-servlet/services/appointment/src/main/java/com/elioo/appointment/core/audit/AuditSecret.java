package com.elioo.appointment.core.audit;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a component of an audit view record whose value is never recorded (a PIN, a token): the
 * kit drops it from every audit event, changed or not. The kit reads the annotation itself, so a
 * secret cannot be recorded by mistake.
 */
@Target(ElementType.RECORD_COMPONENT)
@Retention(RetentionPolicy.RUNTIME)
public @interface AuditSecret {
}
