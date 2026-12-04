package {{root}}.core.config;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import {{root}}.core.filters.UserIdBaggage;

import io.opentelemetry.context.propagation.ContextPropagators;

/**
 * A caller's {@code userId} baggage never enters a request's trace context (GUIDE §7, accepted:
 * P42): Boot's propagators, as Boot builds them from {@code management.tracing.*}, are wrapped so
 * that reading a request's headers drops that one entry ({@link UserIdBaggage#notExtracted}). The
 * token's subject, put by {@code CallerContextFilter} after authentication, is the only
 * {@code userId} a request logs and sends on. Without tracing (a slice test) there is nothing to wrap.
 */
@Configuration(proxyBeanMethods = false)
public class BaggageConfig {

    @Bean
    static BeanPostProcessor callerUserIdBaggageNotExtracted() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof ContextPropagators propagators) {
                    return ContextPropagators.create(UserIdBaggage.notExtracted(propagators.getTextMapPropagator()));
                }
                return bean;
            }
        };
    }
}
