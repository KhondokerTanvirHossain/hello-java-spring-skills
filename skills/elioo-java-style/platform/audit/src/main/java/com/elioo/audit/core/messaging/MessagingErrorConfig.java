package com.elioo.audit.core.messaging;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.ListenerContainerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The listeners' error handling (GUIDE §16, accepted: P50; spec §5.4; GUIDE §17): the
 * {@link CommonErrorHandler} Boot's listener container factory picks up, made by {@link ListenerErrors}, and the pause service it
 * pauses a listener's partitions with between attempts.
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

    /** Poison records go to {@link Quarantine}, never to a dead-letter topic. */
    @Bean
    public CommonErrorHandler messagingErrorHandler(Quarantine quarantine, ListenerContainerPauseService pauses,
            MeterRegistry meterRegistry) {
        return ListenerErrors.errorHandler(quarantine, pauses, meterRegistry);
    }
}
