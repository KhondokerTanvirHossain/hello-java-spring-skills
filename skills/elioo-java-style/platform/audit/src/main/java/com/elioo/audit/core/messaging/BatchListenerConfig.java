package com.elioo.audit.core.messaging;

import org.springframework.boot.kafka.autoconfigure.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties.AckMode;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The container factory a batch listener names (GUIDE §17; an addition to the messaging kit's copy):
 * Boot's own, with batch delivery on and the offsets committed after each poll's batch ({@code BATCH}).
 * The service's default ack mode, {@code RECORD}, is refused with a batch listener. Boot's configurer
 * gives it its own {@link BatchErrors error handler}: the batch is retried in place, whatever the failure.
 */
@Configuration(proxyBeanMethods = false)
public class BatchListenerConfig {

    /** The bean name a {@code @KafkaListener(containerFactory = …)} gives. */
    public static final String BATCH_CONTAINER_FACTORY = "batchListenerContainerFactory";

    @Bean(BATCH_CONTAINER_FACTORY)
    public ConcurrentKafkaListenerContainerFactory<Object, Object> batchListenerContainerFactory(
            ConcurrentKafkaListenerContainerFactoryConfigurer configurer, ConsumerFactory<Object, Object> consumers, Quarantine quarantine,
            MeterRegistry registry) {
        ConcurrentKafkaListenerContainerFactory<Object, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
        configurer.configure(factory, consumers);
        factory.setBatchListener(true);
        factory.setCommonErrorHandler(BatchErrors.errorHandler(quarantine, registry));
        factory.getContainerProperties().setAckMode(AckMode.BATCH);
        return factory;
    }
}
