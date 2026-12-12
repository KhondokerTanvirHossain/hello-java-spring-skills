package com.elioo.appointment.core.config;

import java.util.List;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * GUIDE §9 pool rule: every pool size is set on purpose, never left at a library default. The
 * database pool and the HTTP-client pool are the brakes on what one replica asks of its
 * dependencies. The service refuses to start when any of {@link #POOL_SETTINGS} is not set in its
 * property sources, the same way standard mode refuses to start without a JWT audience.
 *
 * <p>It runs before any ordinary bean is created: a missing setting is reported as itself, not as
 * a binding error later, and no pool opens at a default first.
 */
@Component
public class PoolSettingsCheck implements BeanFactoryPostProcessor, EnvironmentAware {

    /** Each set in {@code application.properties} from an environment variable with a stated default. */
    public static final List<String> POOL_SETTINGS = List.of(
            "spring.r2dbc.pool.max-size",
            // r2dbc-pool waits for a free connection forever without it.
            "spring.r2dbc.pool.max-acquire-time",
            "elioo.http-client.max-connections",
            "elioo.http-client.pending-acquire-max-count",
            "elioo.http-client.connect-timeout",
            "elioo.http-client.response-timeout");

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        for (String property : POOL_SETTINGS) {
            // Blank is missing too: an empty environment variable would leave the library default.
            if (!environment.containsProperty(property) || !StringUtils.hasText(environment.getProperty(property))) {
                throw new IllegalStateException(
                        "Pool setting missing: " + property + " (GUIDE §9: every pool size is set on purpose)");
            }
        }
    }
}
