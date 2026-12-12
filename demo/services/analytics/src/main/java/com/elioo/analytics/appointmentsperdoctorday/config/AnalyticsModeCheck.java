package com.elioo.analytics.appointmentsperdoctorday.config;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import com.elioo.analytics.core.migrate.NotMigrating;

/**
 * Refuses to start the service when its two tenancy switches disagree (P52, GUIDE §19). {@code ANALYTICS_MODE}
 * ({@code spring.liquibase.contexts}, set from it in {@code analytics.properties}) decides which changesets the deploy
 * applies; {@code ELIOO_TENANCY_ENABLED} ({@code elioo.tenancy.enabled}) decides whether a query sets
 * {@code app.tenant} first. They state one fact, and each mismatch breaks the service without an error:
 * <ul>
 *   <li>{@code tenancy} with tenancy off: every raw and report table has forced row-level security and no query sets a
 *       tenant, so the policies hide every row; each report answers 200 with an empty list and the refresh reads
 *       nothing;</li>
 *   <li>{@code single} with tenancy on: the tables have no {@code tenant_id}, so every read and every refresh
 *       fails.</li>
 * </ul>
 * A mode other than {@code single} or {@code tenancy} is refused too: a blank one runs every context's changesets, and
 * any other runs none of the analytics ones.
 *
 * <p>Both mismatches are about the tenancy layer ({@code core/tenancy}), the code that sets {@code app.tenant} before a
 * query. A service built without it never sets a tenant: {@code tenancy} is refused there whatever the switch says, and
 * {@code single} starts with the switch on, which then only names the caller's tenant (its baggage, its logs) and
 * touches no query.
 *
 * <p>It runs before any ordinary bean is created and reads the settings alone, never the database: a service whose
 * database is down starts as it did before, and its readiness probe reports the database. A migrate run
 * ({@link NotMigrating}) is not checked: the deploy has no tenancy layer and applies the changesets of
 * {@code ANALYTICS_MODE}, the same value the service checks here. The message names the settings and the two modes,
 * never another value (D17).
 */
@Component
@NotMigrating
public class AnalyticsModeCheck implements BeanFactoryPostProcessor, EnvironmentAware {

    /** The mode without tenancy: no tenant column, no row-level security. */
    public static final String SINGLE = "single";

    /** The mode with tenancy: a tenant column and forced row-level security on every raw and report table. */
    public static final String TENANCY = "tenancy";

    private static final String MODE = "ANALYTICS_MODE (spring.liquibase.contexts)";

    private static final String TENANCY_SWITCH = "ELIOO_TENANCY_ENABLED (elioo.tenancy.enabled)";

    /** The tenancy layer's settings ({@code core/tenancy}): on the classpath exactly when the service carries it. */
    static final String TENANCY_LAYER = "tenancy.properties";

    private final boolean tenancyLayer;

    private Environment environment;

    /** The check as the service runs it: whether the tenancy layer is there is read from the classpath. */
    public AnalyticsModeCheck() {
        this(new ClassPathResource(TENANCY_LAYER, AnalyticsModeCheck.class.getClassLoader()).exists());
    }

    /**
     * The check with the tenancy layer stated, as a test states it.
     *
     * @param tenancyLayer whether the service carries the tenancy layer
     */
    AnalyticsModeCheck(boolean tenancyLayer) {
        this.tenancyLayer = tenancyLayer;
    }

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        String mode = environment.getProperty("spring.liquibase.contexts", "").trim();
        boolean tenancy = environment.getProperty("elioo.tenancy.enabled", Boolean.class, false);
        if (!SINGLE.equals(mode) && !TENANCY.equals(mode)) {
            throw refused(MODE + " must be " + SINGLE + " or " + TENANCY);
        }
        if (TENANCY.equals(mode) && !tenancyLayer) {
            throw refused(MODE + " is " + TENANCY + " but the service has no tenancy layer (core/tenancy): the tables"
                    + " have forced row-level security and no query would set a tenant, so every report would come back"
                    + " empty");
        }
        if (TENANCY.equals(mode) && !tenancy) {
            throw refused(MODE + " is " + TENANCY + " but " + TENANCY_SWITCH + " is false: the tables have forced"
                    + " row-level security and no query would set a tenant, so every report would come back empty");
        }
        if (SINGLE.equals(mode) && tenancy && tenancyLayer) {
            throw refused(MODE + " is " + SINGLE + " but " + TENANCY_SWITCH + " is true: the tables have no tenant"
                    + " column, so every read and every refresh would fail");
        }
    }

    private static IllegalStateException refused(String reason) {
        return new IllegalStateException("Analytics cannot start (P52): " + reason + ". Set ANALYTICS_MODE=" + TENANCY
                + " with ELIOO_TENANCY_ENABLED=true, or ANALYTICS_MODE=" + SINGLE + " with it false (GUIDE §19)");
    }
}
