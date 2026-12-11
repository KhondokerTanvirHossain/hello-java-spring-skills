package com.elioo.appointment.core.migrate;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Present only in an export run ({@code elioo.export}) of a service rendered without the tenancy layer, which is
 * the one case where the layer's {@code ExportRunner} is not on the class path (P51, R21).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("'${elioo.export:}' != ''")
@ConditionalOnMissingClass(ExportRefusalConfig.LAYER + "ExportRunner")
public class ExportRefusalConfig {

    /** The tenancy layer's package; the runner's name is appended in the annotation (no inline project type). */
    static final String LAYER = "com.elioo.appointment.core.tenancy.";

    @Bean
    @ConditionalOnMissingBean(ExportRefusal.class)
    public ExportRefusal exportRefusal(ConfigurableApplicationContext context) {
        return new ExportRefusal(context, System::exit);
    }
}
