package com.elioo.appointment.core.migrate;

import java.util.Locale;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.PropertyResolver;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Which kind of run this is (P51, R21), read one way everywhere: {@code MigrateModeEnvironment}, {@link NotMigrating}
 * and every bean of a migrate or export run decide on these, so they never disagree. A run mode is set when its
 * property has a value that is not blank: {@code --elioo.migrate=" "} is a normal run, with its scheduled work. The
 * value is only ever compared, never put into an expression, so no value can break the conditions.
 */
public final class RunMode {

    private RunMode() {
    }

    /** {@code elioo.migrate} is set: a migrate run ({@code deploy}, {@code watch}, or a value the runner refuses). */
    public static boolean migrating(PropertyResolver environment) {
        return isSet(environment, "elioo.migrate");
    }

    /** {@code elioo.export} is set: a tenant export run. */
    public static boolean exporting(PropertyResolver environment) {
        return isSet(environment, "elioo.export");
    }

    /** A migrate watch: {@code elioo.migrate} read as {@code MigrateMode} reads it, stripped and in any case. */
    public static boolean watching(PropertyResolver environment) {
        String value = environment.getProperty("elioo.migrate");
        return value != null && "watch".equals(value.strip().toLowerCase(Locale.ROOT));
    }

    /** Whether {@code key} has a value that is not blank. */
    public static boolean isSet(PropertyResolver environment, String key) {
        String value = environment.getProperty(key);
        return value != null && !value.isBlank();
    }

    /** A normal run: neither a migrate run nor an export run ({@link NotMigrating}). */
    public static final class Normal extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            PropertyResolver environment = context.getEnvironment();
            return migrating(environment) || exporting(environment)
                    ? ConditionOutcome.noMatch("a migrate or export run")
                    : ConditionOutcome.match("a normal run");
        }
    }

    /** A migrate run: {@code elioo.migrate} is set. */
    public static final class Migrate extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return migrating(context.getEnvironment()) ? ConditionOutcome.match("a migrate run")
                    : ConditionOutcome.noMatch("no migrate run");
        }
    }

    /** An export run: {@code elioo.export} is set. */
    public static final class Export extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return exporting(context.getEnvironment()) ? ConditionOutcome.match("an export run")
                    : ConditionOutcome.noMatch("no export run");
        }
    }

    /** A migrate watch ({@link #watching}). */
    public static final class Watch extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return watching(context.getEnvironment()) ? ConditionOutcome.match("a migrate watch")
                    : ConditionOutcome.noMatch("no migrate watch");
        }
    }

    /** An export run or a migrate watch: the two runs that export a tenant. */
    public static final class ExportOrWatch extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            PropertyResolver environment = context.getEnvironment();
            return exporting(environment) || watching(environment)
                    ? ConditionOutcome.match("an export run or a migrate watch")
                    : ConditionOutcome.noMatch("neither an export run nor a migrate watch");
        }
    }
}
