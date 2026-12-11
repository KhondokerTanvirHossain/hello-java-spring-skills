package com.elioo.appointment.core.messaging;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.SmartApplicationListener;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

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
 * consumer ignores (its copy already has those versions). Two republishers of one topic fail the
 * run at its start. Without the property it does nothing, and takes no republisher.
 *
 * <p>With tenancy (P51) a {@link RepublishTenants} bean lists the tenants, and the republisher runs once per tenant, in
 * that order, one after another, each with the tenant in its Reactor context ({@link TenantContext#with}), so each page
 * is written in the tenant's transaction and its events carry the tenant. Each tenant's count is logged
 * ({@code Republished: topic=…, tenant=…, count=…}), then the total. The first tenant that fails ends the run with 1
 * (ERROR naming the tenant); the tenants before it stay written. Tenants that cannot be listed (the directory not read
 * in time; the listing waits on a thread of the bounded-elastic scheduler, never a reactive one) fail the run with 1
 * before anything is written.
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
    private final ObjectProvider<Republisher> republishers;
    private final ObjectProvider<RepublishTenants> tenants;
    private final ConfigurableApplicationContext context;
    private final IntConsumer exit;
    /** True once start-up has finished; false if the context closed before it did. */
    private final CompletableFuture<Boolean> started = new CompletableFuture<>();

    /**
     * @param republishers every {@link Republisher} bean, taken only when a run republishes: a
     *                     republisher reaches its repository, and a runner that took it when it was
     *                     made could need that repository before the repository can be made
     * @param tenants      the {@link RepublishTenants} bean of a service with tenancy; none without it
     */
    public RepublishRunner(MessagingProperties properties, ObjectProvider<Republisher> republishers,
            ObjectProvider<RepublishTenants> tenants, ConfigurableApplicationContext context, IntConsumer exit) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.republishers = Objects.requireNonNull(republishers, "republishers");
        this.tenants = Objects.requireNonNull(tenants, "tenants");
        this.context = Objects.requireNonNull(context, "context");
        this.exit = Objects.requireNonNull(exit, "exit");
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
        Map<String, Republisher> byTopic = byTopic();
        Republisher republisher = byTopic.get(topic);
        if (republisher == null) {
            log.error("Republish refused, no republisher for the topic: topic={}, known topics={}", topic,
                    byTopic.keySet());
            exitWith(UNKNOWN_TOPIC);
            return;
        }
        CompletableFuture<Integer> outcome = new CompletableFuture<>();
        RepublishTenants perTenant = tenants.getIfAvailable();
        Mono<Long> republish = perTenant == null ? republisher.republishAll().defaultIfEmpty(0L)
                : republishPerTenant(topic, republisher, perTenant);
        republish
                .doOnNext(count -> log.info("Republished: topic={}, count={}", topic, count))
                .map(count -> 0)
                .onErrorResume(e -> {
                    if (e instanceof TenantFailed failed) {
                        log.error("Republish failed: topic={}, tenant={}, error={}", topic, failed.tenant,
                                ErrorCodes.of(failed.getCause()), failed.getCause());
                    } else {
                        log.error("Republish failed: topic={}, error={}", topic, ErrorCodes.of(e), e);
                    }
                    return Mono.just(FAILED);
                })
                .subscribe(outcome::complete, outcome::completeExceptionally);
        Thread.ofPlatform().name(THREAD_NAME).daemon(false).start(() -> finish(outcome));
    }

    /**
     * The republisher once per tenant, one after another, each with its tenant in the context; the tenants are listed on
     * a bounded-elastic thread, as the listing may wait for the directory.
     */
    private static Mono<Long> republishPerTenant(String topic, Republisher republisher, RepublishTenants perTenant) {
        return Mono.fromCallable(perTenant::tenants)
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(Flux::fromIterable)
                .concatMap(tenant -> republisher.republishAll()
                        .defaultIfEmpty(0L)
                        .contextWrite(TenantContext.with(tenant))
                        .doOnNext(count -> log.info("Republished: topic={}, tenant={}, count={}", topic, tenant, count))
                        .onErrorMap(e -> new TenantFailed(tenant, e)))
                .reduce(0L, Long::sum);
    }

    /** A tenant's republish that failed: its cause is what failed, logged by class with the tenant. */
    private static final class TenantFailed extends RuntimeException {

        private final String tenant;

        TenantFailed(String tenant, Throwable cause) {
            super("Republish failed for a tenant", cause, false, false);
            this.tenant = tenant;
        }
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

    /**
     * Every republisher by its topic, taken now.
     *
     * @throws IllegalStateException two republishers own one topic: the run fails to start
     */
    private Map<String, Republisher> byTopic() {
        Map<String, Republisher> byTopic = new LinkedHashMap<>();
        republishers.orderedStream().forEach(republisher -> {
            if (byTopic.putIfAbsent(republisher.topic(), republisher) != null) {
                throw new IllegalStateException("Two republishers for topic " + republisher.topic());
            }
        });
        return byTopic;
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
