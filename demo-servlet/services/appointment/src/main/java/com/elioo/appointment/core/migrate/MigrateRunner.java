package com.elioo.appointment.core.migrate;

import java.util.Objects;
import java.util.Optional;
import java.util.function.IntConsumer;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import lombok.extern.slf4j.Slf4j;

/**
 * The migrate run mode (P51): with {@code --elioo.migrate=deploy} the service applies its changelogs
 * through its {@link MigrationPlan}, closes the context and exits with the plan's code (0, or 1 when
 * something failed). With {@code watch} it does the same, then stays up for new tenants until the context
 * closes; a plan with nothing to watch (no tenancy) refuses it: ERROR, exit 2, as for an unknown value.
 * Without the property it does nothing.
 *
 * <p>The exit closes the context ({@link SpringApplication#exit}), then hands the code to {@code exit}:
 * {@code System::exit} in the service, a recorder in a test.
 */
@Slf4j
public final class MigrateRunner implements ApplicationRunner {

    /** The exit code of a migrate that failed. */
    static final int FAILED = 1;
    /** The exit code of a usage error: {@code watch} without tenancy, an unknown value. */
    static final int USAGE = 2;

    private final MigrateProperties properties;
    private final MigrationPlan plan;
    private final ConfigurableApplicationContext context;
    private final IntConsumer exit;

    public MigrateRunner(MigrateProperties properties, MigrationPlan plan, ConfigurableApplicationContext context,
            IntConsumer exit) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.plan = Objects.requireNonNull(plan, "plan");
        this.context = Objects.requireNonNull(context, "context");
        this.exit = Objects.requireNonNull(exit, "exit");
    }

    @Override
    public void run(ApplicationArguments args) {
        Optional<MigrateMode> mode;
        try {
            mode = properties.migrateMode();
        } catch (IllegalArgumentException e) {
            log.error("elioo.migrate must be deploy or watch");
            exitWith(USAGE);
            return;
        }
        if (mode.isEmpty()) {
            return;
        }
        if (mode.get() == MigrateMode.WATCH && !plan.watches()) {
            log.error("elioo.migrate=watch needs tenancy");
            exitWith(USAGE);
            return;
        }
        int code = plan.deploy();
        if (mode.get() == MigrateMode.DEPLOY || code != 0) {
            exitWith(code);
            return;
        }
        try {
            plan.watch();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void exitWith(int code) {
        exit.accept(SpringApplication.exit(context, () -> code));
    }
}
