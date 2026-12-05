package com.elioo.appointment.core.messaging;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.SmartApplicationListener;

import com.elioo.appointment.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Republish as a run mode of the service (P50, spec §5.3). Started with
 * {@code --elioo.messaging.republish=<topic>}, the service runs that topic's {@link Republisher},
 * which writes every live entity to the outbox as {@code UPDATED} at its current version; it logs
 * {@code Republished: topic=…, count=…}, closes the context and exits with 0. The relay and the
 * listeners do not start in such a run ({@link ListenersOffWhenRepublishing}): a running instance
 * of the service sends what it wrote.
 *
 * <p>A topic no republisher owns is refused: ERROR naming it and the known topics, exit 2. A
 * republish that fails logs ERROR by the error's class and exits with 1; the pages written before
 * the failure stay in the outbox, and running it again only writes them once more, which a
 * consumer ignores (its copy already has those versions). Without the property it does nothing.
 *
 * <p>Nothing blocks a reactive thread: the runner subscribes and returns, and start-up goes on
 * while the republish runs. The end is handled on a thread of its own ({@value #THREAD_NAME}, not
 * a daemon), which keeps the JVM alive until the exit whether or not the service runs a web server,
 * and which waits for start-up to finish ({@link ApplicationReadyEvent}) before it closes the
 * context, so a republish that ends at once never closes the context under the start-up still
 * running. A start-up that fails instead (the context closes first) ends the wait without an exit
 * of its own: Spring Boot reports that failure and ends the process. Anything that goes wrong on
 * that thread exits with 1, so the process never stays up after a republish. The exit closes the
 * context ({@link SpringApplication#exit}), then hands the code to {@code exit}:
 * {@code System::exit} in the service, a recorder in a test.
 */
@Slf4j
public final class RepublishRunner implements ApplicationRunner, SmartApplicationListener {

    /** The thread that waits for the republish and exits, as thread dumps show it. */
    public static final String THREAD_NAME = "elioo-republish";

    /** The exit code of a republish that failed. */
    static final int FAILED = 1;
    /** The exit code of a topic no republisher owns. */
    static final int UNKNOWN_TOPIC = 2;

    private final MessagingProperties properties;
    private final Map<String, Republisher> republishers;
    private final ConfigurableApplicationContext context;
    private final IntConsumer exit;
    /** True once start-up has finished; false if the context closed before it did. */
    private final CompletableFuture<Boolean> started = new CompletableFuture<>();

    /**
     * @throws IllegalStateException two republishers own one topic
     */
    public RepublishRunner(MessagingProperties properties, List<Republisher> republishers,
            ConfigurableApplicationContext context, IntConsumer exit) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.context = Objects.requireNonNull(context, "context");
        this.exit = Objects.requireNonNull(exit, "exit");
        this.republishers = new LinkedHashMap<>();
        for (Republisher republisher : republishers) {
            if (this.republishers.putIfAbsent(republisher.topic(), republisher) != null) {
                throw new IllegalStateException("Two republishers for topic " + republisher.topic());
            }
        }
    }

    @Override
    public boolean supportsEventType(Class<? extends ApplicationEvent> eventType) {
        return ApplicationReadyEvent.class.isAssignableFrom(eventType)
                || ContextClosedEvent.class.isAssignableFrom(eventType);
    }

    /** Start-up has finished, or the context closed before it did. */
    @Override
    public void onApplicationEvent(ApplicationEvent event) {
        started.complete(event instanceof ApplicationReadyEvent);
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.republishing()) {
            return;
        }
        String topic = properties.republish().strip();
        Republisher republisher = republishers.get(topic);
        if (republisher == null) {
            log.error("Republish refused, no republisher for the topic: topic={}, known topics={}", topic,
                    republishers.keySet());
            exitWith(UNKNOWN_TOPIC);
            return;
        }
        CompletableFuture<Integer> outcome = new CompletableFuture<>();
        republisher.republishAll()
                .defaultIfEmpty(0L)
                .doOnNext(count -> log.info("Republished: topic={}, count={}", topic, count))
                .map(count -> 0)
                .onErrorResume(e -> {
                    log.error("Republish failed: topic={}, error={}", topic, ErrorCodes.of(e), e);
                    return Mono.just(FAILED);
                })
                .subscribe(outcome::complete, outcome::completeExceptionally);
        Thread.ofPlatform().name(THREAD_NAME).daemon(false).start(() -> finish(outcome));
    }

    /** Waits for start-up, then for the republish, then exits with its code; 1 if anything fails here. */
    private void finish(CompletableFuture<Integer> outcome) {
        int code = FAILED;
        try {
            if (!started.get()) {
                return;
            }
            code = outcome.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Republish interrupted while waiting: exiting with {}", FAILED);
        } catch (Throwable e) {
            log.error("Republish failed: error={}", ErrorCodes.of(e), e);
        }
        exitWith(code);
    }

    /** Closes the context and exits; a code of 0 becomes 1 if closing fails. */
    private void exitWith(int code) {
        int status = code == 0 ? FAILED : code;
        try {
            status = SpringApplication.exit(context, () -> code);
        } catch (Throwable e) {
            log.error("Closing the context failed: error={}", ErrorCodes.of(e), e);
        }
        exit.accept(status);
    }
}
