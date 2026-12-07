package com.elioo.appointment.core.messaging;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.util.StringUtils;

/**
 * In a run that republishes a topic ({@code elioo.messaging.republish}) no listener container
 * starts, whatever {@code spring.kafka.listener.auto-startup} or a listener's own
 * {@code autoStartup} says: the run writes the outbox and exits, it consumes nothing (P50, spec
 * §5.3). Every container is switched off before anything starts it:
 * <ul>
 *   <li>every listener container factory, as it is made;</li>
 *   <li>every container declared as a bean, as it is made;</li>
 *   <li>every container of {@link KafkaListenerEndpointRegistry} (each {@code @KafkaListener},
 *       including one that sets {@code autoStartup = "true"}), in the first lifecycle phase: the
 *       registry has made them by then and starts them in a later phase, each only if its
 *       {@code autoStartup} is still on.</li>
 * </ul>
 * Outside such a run it changes nothing. Made from a static bean method: a post-processor is made
 * before the beans it processes, so it reads the property from the environment.
 */
public final class ListenersOffWhenRepublishing implements BeanPostProcessor, SmartLifecycle, BeanFactoryAware {

    /** The topic a run republishes ({@link MessagingProperties#republish()}). */
    static final String REPUBLISH_PROPERTY = "elioo.messaging.republish";

    private final boolean republishing;
    private BeanFactory beanFactory;
    private volatile boolean running;

    public ListenersOffWhenRepublishing(Environment environment) {
        this.republishing = StringUtils.hasText(environment.getProperty(REPUBLISH_PROPERTY));
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) {
        this.beanFactory = beanFactory;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (republishing) {
            if (bean instanceof AbstractKafkaListenerContainerFactory<?, ?, ?> factory) {
                factory.setAutoStartup(false);
            } else if (bean instanceof MessageListenerContainer container) {
                container.setAutoStartup(false);
            }
        }
        return bean;
    }

    /** Switches off the registry's containers, before the registry's own phase starts them. */
    @Override
    public void start() {
        if (republishing) {
            beanFactory.getBeanProvider(KafkaListenerEndpointRegistry.class).ifAvailable(registry ->
                    registry.getListenerContainers().forEach(container -> container.setAutoStartup(false)));
        }
        running = true;
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** First of all phases: the registry and container beans start in a later one. */
    @Override
    public int getPhase() {
        return Integer.MIN_VALUE;
    }
}
