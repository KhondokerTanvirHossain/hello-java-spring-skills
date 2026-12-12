package com.elioo.appointment.core.migrate;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.context.annotation.Conditional;

/**
 * Marks a bean or configuration that a migrate run ({@code --elioo.migrate=deploy|watch}) must not
 * start: scheduled jobs, lifecycles, runners (P51). A tenant export run ({@code --elioo.export=<slug>},
 * R21) is a run of the same kind and starts none of them either. The kit's own carry it; a service puts
 * it on its own scheduled work. On a component that scanning finds ({@code @Component}), put it on the
 * class. On a bean a {@code @Bean} method makes, put it on that method (or its configuration class), not
 * on the bean's class: a class made by a {@code @Bean} method is not tested for it. The run is told as
 * {@code MigrateModeEnvironment} tells it ({@link RunMode}): a blank value is a normal run.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Conditional(RunMode.Normal.class)
public @interface NotMigrating {
}
