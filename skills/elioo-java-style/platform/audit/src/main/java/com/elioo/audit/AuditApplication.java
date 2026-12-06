package com.elioo.audit;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The audit service's entry point (GUIDE §17). With no flag it serves. A run mode flag
 * ({@link RunMode}) makes it a one-shot run: no web server, no Kafka listener, and the process
 * exits with the code the mode's runner gives. {@code migrate} and {@code retention-run} activate
 * the {@code owner} profile, the only place the migration owner's credentials are read.
 */
@SpringBootApplication
public class AuditApplication {

    public static final String RUN_MODE_PROPERTY = "elioo.audit.run-mode";

    public static void main(String[] args) {
        ConfigurableApplicationContext context = start(args);
        if (RunMode.from(args).oneShot()) {
            System.exit(SpringApplication.exit(context));
        }
    }

    /**
     * Builds and runs the application for the mode the arguments select. For a one-shot mode the run
     * is over when this returns; {@link SpringApplication#exit} gives its exit code and closes the
     * context.
     */
    public static ConfigurableApplicationContext start(String... args) {
        RunMode mode = RunMode.from(args);
        SpringApplicationBuilder builder = new SpringApplicationBuilder(AuditApplication.class);
        if (!mode.oneShot()) {
            return builder.run(args);
        }
        builder.web(WebApplicationType.NONE);
        if (mode.asOwner()) {
            builder.profiles("owner");
        }
        // Command-line arguments outrank application.properties: a one-shot run never starts a listener, and
        // only the migrate run migrates (the owner profile turns Liquibase on; the retention run shares the profile).
        String[] oneShotArgs = new String[args.length + 3];
        System.arraycopy(args, 0, oneShotArgs, 0, args.length);
        oneShotArgs[args.length] = "--" + RUN_MODE_PROPERTY + "=" + mode;
        oneShotArgs[args.length + 1] = "--spring.kafka.listener.auto-startup=false";
        oneShotArgs[args.length + 2] = "--spring.liquibase.enabled=" + (mode == RunMode.MIGRATE);
        return builder.run(oneShotArgs);
    }
}
