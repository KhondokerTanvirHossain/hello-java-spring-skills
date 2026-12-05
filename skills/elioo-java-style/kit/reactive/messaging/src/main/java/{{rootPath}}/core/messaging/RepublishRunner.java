package {{root}}.core.messaging;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntConsumer;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import {{root}}.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;
import reactor.core.scheduler.Schedulers;

/**
 * Republish as a run mode of the service (P50, spec §5.3). Started with
 * {@code --elioo.messaging.republish=<topic>}, the service runs that topic's {@link Republisher},
 * which writes every live entity to the outbox as {@code UPDATED} at its current version; it logs
 * {@code Republished: topic=…, count=…}, closes the context and exits with 0. The relay and the
 * listeners do not start in such a run ({@link MessagingConfig}): a running instance of the
 * service sends what it wrote.
 *
 * <p>A topic no republisher owns is refused: ERROR naming it and the known topics, exit 2. A
 * republish that fails logs ERROR by the error's class and exits with 1; the pages written before
 * the failure stay in the outbox, and running it again only writes them once more, which a
 * consumer ignores (its copy already has those versions). Without the property it does nothing.
 *
 * <p>Nothing blocks: the runner subscribes and returns, and the start-up ends while the republish
 * runs. Its end is handled on a bounded-elastic thread, never the database driver's event loop,
 * because closing the context there would dispose the pool from one of its own threads. The exit
 * closes the context ({@link SpringApplication#exit}), then hands the code to {@code exit}:
 * {@code System::exit} in the service, a recorder in a test.
 */
@Slf4j
public final class RepublishRunner implements ApplicationRunner {

    /** The exit code of a republish that failed. */
    static final int FAILED = 1;
    /** The exit code of a topic no republisher owns. */
    static final int UNKNOWN_TOPIC = 2;

    private final MessagingProperties properties;
    private final Map<String, Republisher> republishers;
    private final ConfigurableApplicationContext context;
    private final IntConsumer exit;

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
        republisher.republishAll()
                .defaultIfEmpty(0L)
                .publishOn(Schedulers.boundedElastic())
                .subscribe(count -> {
                    log.info("Republished: topic={}, count={}", topic, count);
                    exitWith(0);
                }, e -> {
                    log.error("Republish failed: topic={}, error={}", topic, ErrorCodes.of(e), e);
                    exitWith(FAILED);
                });
    }

    private void exitWith(int code) {
        exit.accept(SpringApplication.exit(context, () -> code));
    }
}
