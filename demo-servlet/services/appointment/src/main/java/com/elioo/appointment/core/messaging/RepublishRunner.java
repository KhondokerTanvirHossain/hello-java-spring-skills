package com.elioo.appointment.core.messaging;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntConsumer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;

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
 * that order, with the tenant bound ({@link TenantContext#open}), so each page is written in the tenant's transaction
 * and its events carry the tenant. Each tenant's count is logged ({@code Republished: topic=…, tenant=…, count=…}),
 * then the total. The first tenant that fails ends the run with 1 (ERROR naming the tenant); the tenants before it stay
 * written. Tenants that cannot be listed (the directory not read in time) fail the run with 1 before anything is
 * written.
 *
 * <p>The exit closes the context ({@link SpringApplication#exit}), then hands the code to
 * {@code exit}: {@code System::exit} in the service, a recorder in a test.
 */
@Slf4j
public final class RepublishRunner implements ApplicationRunner {

    /** The exit code of a republish that failed. */
    static final int FAILED = 1;
    /** The exit code of a topic no republisher owns. */
    static final int UNKNOWN_TOPIC = 2;

    private final MessagingProperties properties;
    private final ObjectProvider<Republisher> republishers;
    private final ObjectProvider<RepublishTenants> tenants;
    private final ConfigurableApplicationContext context;
    private final IntConsumer exit;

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
        RepublishTenants perTenant = tenants.getIfAvailable();
        long count = 0;
        String tenant = null;
        try {
            if (perTenant == null) {
                count = republisher.republishAll();
            } else {
                for (String slug : perTenant.tenants()) {
                    tenant = slug;
                    long written;
                    try (TenantContext.Scope scope = TenantContext.open(slug)) {
                        written = republisher.republishAll();
                    }
                    log.info("Republished: topic={}, tenant={}, count={}", topic, slug, written);
                    count += written;
                }
            }
        } catch (RuntimeException e) {
            if (tenant == null) {
                log.error("Republish failed: topic={}, error={}", topic, ErrorCodes.of(e), e);
            } else {
                log.error("Republish failed: topic={}, tenant={}, error={}", topic, tenant, ErrorCodes.of(e), e);
            }
            exitWith(FAILED);
            return;
        }
        log.info("Republished: topic={}, count={}", topic, count);
        exitWith(0);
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

    private void exitWith(int code) {
        exit.accept(SpringApplication.exit(context, () -> code));
    }
}
