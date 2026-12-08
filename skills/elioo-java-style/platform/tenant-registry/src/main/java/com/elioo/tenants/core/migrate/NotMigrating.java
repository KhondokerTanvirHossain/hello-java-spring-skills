package com.elioo.tenants.core.migrate;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;

/**
 * Marks a bean or configuration that a migrate run ({@code --elioo.migrate=deploy|watch}) must not
 * start: scheduled jobs, lifecycles, runners (P51). The kit's own carry it; a service puts it on its own
 * scheduled work. Put it on the {@code @Bean} method (or the configuration class) that makes the bean,
 * not on the bean's class: a class made by a {@code @Bean} method is not tested for it.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnExpression("'${elioo.migrate:}' == ''")
public @interface NotMigrating {
}
