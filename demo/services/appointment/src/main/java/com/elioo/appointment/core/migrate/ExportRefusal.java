package com.elioo.appointment.core.migrate;

import java.util.Objects;
import java.util.function.IntConsumer;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import lombok.extern.slf4j.Slf4j;

/**
 * The tenant export run mode of a service without the tenancy layer (P51, R21): {@code --elioo.export=<slug>}
 * is a run that exports, and only the layer's {@code ExportRunner} can. Without it the run would start a context
 * that does nothing and report success, so this refuses it as a usage error, as {@link MigrateRunner} refuses
 * {@code watch} without tenancy: ERROR, the context closed, exit 2. A test replaces it with one that records its
 * exit instead of ending the JVM.
 */
@Slf4j
public final class ExportRefusal implements ApplicationRunner {

    /** The exit code of a usage error. */
    static final int USAGE = 2;

    private final ConfigurableApplicationContext context;
    private final IntConsumer exit;

    public ExportRefusal(ConfigurableApplicationContext context, IntConsumer exit) {
        this.context = Objects.requireNonNull(context, "context");
        this.exit = Objects.requireNonNull(exit, "exit");
    }

    @Override
    public void run(ApplicationArguments args) {
        log.error("elioo.export needs the tenancy layer: this service exports nothing");
        exit.accept(SpringApplication.exit(context, () -> USAGE));
    }
}
