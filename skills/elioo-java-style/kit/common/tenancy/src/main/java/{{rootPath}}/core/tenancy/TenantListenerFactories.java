package {{root}}.core.tenancy;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory;
import org.springframework.kafka.listener.CompositeRecordInterceptor;
import org.springframework.kafka.listener.RecordInterceptor;

/**
 * Puts {@link TenantRecordInterceptor} on every listener container factory as it is made (P51), so every
 * {@code @KafkaListener} of a service with tenancy works in its record's tenant, and refuses a record without one. An
 * interceptor the factory already has (a service's own) runs after it, inside the tenant. Made from a static bean
 * method: a post-processor is made before the beans it processes.
 */
public final class TenantListenerFactories implements BeanPostProcessor {

    private final TenantRecordInterceptor interceptor = new TenantRecordInterceptor();

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof AbstractKafkaListenerContainerFactory factory) {
            RecordInterceptor own = factory.getRecordInterceptor();
            factory.setRecordInterceptor(own == null ? interceptor : new CompositeRecordInterceptor(interceptor, own));
        }
        return bean;
    }
}
