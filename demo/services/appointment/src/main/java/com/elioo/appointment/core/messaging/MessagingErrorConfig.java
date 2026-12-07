package com.elioo.appointment.core.messaging;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.ListenerContainerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The listeners' error handling (GUIDE §16, accepted: P50; spec §5.4): the {@link CommonErrorHandler}
 * Boot's listener container factory picks up, made by {@link DeadLetters}, and the pause service it
 * pauses a listener's partitions with between attempts. Spring Kafka is the same on both stacks, so
 * this is common.
 */
@Configuration(proxyBeanMethods = false)
public class MessagingErrorConfig {

    /**
     * One thread that resumes paused listeners when their back-off ends. Not a default candidate: an
     * injection point that asks for any {@link TaskScheduler} never gets it, and Boot still makes its
     * own scheduler for {@code @Scheduled} work.
     */
    @Bean(defaultCandidate = false)
    public ThreadPoolTaskScheduler messagingPauseScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("messaging-pause-");
        return scheduler;
    }

    @Bean
    public ListenerContainerPauseService listenerContainerPauseService(ListenerContainerRegistry registry,
            @Qualifier("messagingPauseScheduler") TaskScheduler messagingPauseScheduler) {
        return new ListenerContainerPauseService(registry, messagingPauseScheduler);
    }

    /** Dead letters go to {@code <spring.application.name>.dlt.<source topic>}. */
    @Bean
    public CommonErrorHandler messagingErrorHandler(KafkaTemplate<String, String> kafkaTemplate,
            @Value("${spring.application.name}") String serviceName, ListenerContainerPauseService pauses,
            MeterRegistry meterRegistry) {
        return DeadLetters.errorHandler(kafkaTemplate, serviceName, pauses, meterRegistry);
    }
}
