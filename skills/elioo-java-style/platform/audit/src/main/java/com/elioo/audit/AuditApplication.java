package com.elioo.audit;

import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;

import com.elioo.audit.cli.RunOutput;

/**
 * The audit service's entry point (GUIDE §17). With no flag it serves. A run mode flag
 * ({@link RunMode}) makes it a one-shot run: no web server, no Kafka listener, and the process
 * exits with the code the mode's runner gives. {@code migrate} and {@code retention-run} activate
 * the {@code owner} profile, the only place the migration owner's credentials are read.
 */
@SpringBootApplication
public class AuditApplication {

    public static final String RUN_MODE_PROPERTY = "elioo.audit.run-mode";
    /** Where logback writes ({@code logback-spring.xml}): stdout for the service, stderr for a one-shot run. */
    public static final String LOG_TARGET_PROPERTY = "elioo.audit.log-target";
    /** The tenancy switch; off in the owner's runs, whatever the environment says ({@link RunModeSettings}). */
    static final String TENANCY_PROPERTY = "elioo.audit.tenancy.enabled";
    /** The exit code for arguments that are not a run mode, or a run mode's own usage error. */
    public static final int USAGE_ERROR = 2;
    /** What {@link #launch} returns when the service is running. */
    public static final int SERVING = -1;

    public static void main(String[] args) {
        int code = launch(args);
        if (code != SERVING) {
            System.exit(code);
        }
    }

    /**
     * Does what the arguments ask for.
     *
     * @return {@link #SERVING} when the service is up (the process stays); otherwise the exit code: a one-shot
     *         run's own, or {@link #USAGE_ERROR} when the arguments are not a run mode
     */
    public static int launch(String... args) {
        RunMode mode;
        try {
            mode = RunMode.from(args);
        } catch (UsageException e) {
            // No logging yet: one line for the operator at the terminal.
            RunOutput.stderr().println("usage error: " + e.describe());
            return USAGE_ERROR;
        }
        ConfigurableApplicationContext context = start(args);
        return mode.oneShot() ? SpringApplication.exit(context) : SERVING;
    }

    /**
     * Builds and runs the application for the mode the arguments select. For a one-shot mode the run
     * is over when this returns; {@link SpringApplication#exit} gives its exit code and closes the
     * context.
     *
     * @throws IllegalArgumentException the arguments are not a valid run mode ({@link RunMode#from}); {@code main}
     *                                  exits 2 for it
     */
    public static ConfigurableApplicationContext start(String... args) {
        RunMode mode = RunMode.from(args);
        SpringApplicationBuilder builder = new SpringApplicationBuilder(AuditApplication.class);
        builder.listeners(new RunModeSettings(mode));
        if (!mode.oneShot()) {
            return builder.run(args);
        }
        builder.web(WebApplicationType.NONE);
        if (mode.asOwner()) {
            builder.profiles("owner");
        }
        return builder.run(args);
    }

    /**
     * The settings the mode decides, as the first property source: above the command line, the environment and
     * every properties file, so nothing a deployment sets can change them. The mode itself (read by the beans
     * that exist in one mode only), no Kafka listener and no Liquibase outside the mode that needs it, and, in a
     * one-shot run, logs on stderr: stdout is the run's result (a verify report), nothing else. The owner's runs
     * (migrate, retention) make no tenancy beans: they answer no command and need none of the tenancy settings. The
     * migrate still reads {@code AUDIT_TENANCY_ENABLED} itself, as a Liquibase parameter, to grant or revoke the
     * tenant removal.
     */
    private record RunModeSettings(RunMode mode) implements ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {

        @Override
        public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
            Map<String, Object> settings = new HashMap<>();
            settings.put(RUN_MODE_PROPERTY, mode.name());
            if (mode.oneShot()) {
                settings.put("spring.kafka.listener.auto-startup", "false");
                settings.put("spring.liquibase.enabled", Boolean.toString(mode == RunMode.MIGRATE));
                settings.put(LOG_TARGET_PROPERTY, "System.err");
                // The local profile shows the banner, on stdout: a verify report must be the only thing there.
                settings.put("spring.main.banner-mode", "off");
            }
            if (mode.asOwner()) {
                settings.put(TENANCY_PROPERTY, "false");
            }
            event.getEnvironment().getPropertySources().addFirst(new MapPropertySource("auditRunMode", settings));
        }

        /** Before the logging system reads the environment. */
        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }
}
