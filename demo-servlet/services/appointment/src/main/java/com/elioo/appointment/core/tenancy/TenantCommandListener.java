package com.elioo.appointment.core.tenancy;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.KafkaOperations;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Answers the registry's commands in a migrate watch (P51, R21; plan 2 R4): one platform thread,
 * {@code elioo-tenant-commands}, reads {@code platform.tenant-command.v1} with a plain consumer in the group
 * {@code <service>-tenant-commands}, one command at a time. A command of kind {@code export} for a tenant the directory
 * places in this service's context (and has not removed) is exported ({@link TenantExporter}) to
 * {@code elioo.export.destination}, and answered with one {@link TenantCommandResult} on
 * {@code platform.tenant-command-result.v1}, keyed {@code <slug>:<service>} with the {@code tenant-id} header; a failure is
 * a {@code failed} result named by the exception's class, an empty destination included. Any other kind, or a tenant
 * not placed here, is ignored; a value that is no command is ignored with one WARN naming its partition and offset.
 *
 * <p>A command's offset is committed once its result is acknowledged by the broker, so a command is answered at least
 * once: one whose answer was lost is exported again, and as its key is taken by then, answered {@code failed}
 * ({@code IllegalStateException}); the registry sends each attempt with a new command id. A group with no offset yet
 * starts at the topic's beginning, so a command sent while no watch ran is still answered. A result that could not be
 * published is tried again every 10 s until it lands or the watch ends.
 *
 * <p>The watch starts it once its deploy phase succeeded ({@link TenantMigrationPlan}), not the context. As the context
 * closes it takes no new command and waits for the one it answers, at most 30 s; an export cut short there is answered
 * by the next watch.
 */
@Slf4j
public final class TenantCommandListener implements SmartLifecycle {

    /** The name of the reading thread. */
    public static final String THREAD_NAME = "elioo-tenant-commands";
    /** The one kind a service answers; {@code remove-audit} is the audit service's. */
    static final String EXPORT = "export";

    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");
    private static final Duration POLL = Duration.ofMillis(200);
    private static final long RETRY_MILLIS = 1000;
    private static final long REPORT_RETRY_MILLIS = 10_000;
    private static final long STOP_WAIT_SECONDS = 30;
    /** One command is held while it is exported: as long as the registry waits for an export, before the group drops it. */
    private static final Duration EXPORT_MAX = Duration.ofHours(6);

    private final Map<String, Object> consumerProperties;
    private final String topic;
    private final String resultTopic;
    private final TenantDirectory directory;
    private final TenantExporter exporter;
    private final ExportDestination destination;
    private final KafkaOperations<String, String> results;
    private final JsonMapper mapper;
    private final Clock clock;
    private final Function<Map<String, Object>, Consumer<String, String>> consumers;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile CountDownLatch stopped = new CountDownLatch(0);
    private volatile Thread thread;

    /** One command of the topic, as read. */
    private record Command(UUID commandId, String tenantId, String kind) {
    }

    /**
     * @param consumerProperties the service's consumer settings (brokers, security): the group, the commit, the offset
     *                           reset, the batch and the deserializers are set here whatever they say
     * @param topic              {@code platform.tenant-command.v1} ({@code elioo.tenancy.command-topic})
     * @param resultTopic        {@code platform.tenant-command-result.v1} ({@code elioo.tenancy.command-result-topic})
     * @param destination        {@code elioo.export.destination}; null when it is empty
     * @param results            the producer the results go out on (the migration reports' own)
     * @param clock              each result's {@code at} (D2)
     */
    public TenantCommandListener(Map<String, Object> consumerProperties, String topic, String resultTopic,
            TenantDirectory directory, TenantExporter exporter, ExportDestination destination,
            KafkaOperations<String, String> results, JsonMapper mapper, Clock clock) {
        this(consumerProperties, topic, resultTopic, directory, exporter, destination, results, mapper, clock,
                KafkaConsumer::new);
    }

    /** As the public constructor, with the consumer made by {@code consumers} (tests). */
    TenantCommandListener(Map<String, Object> consumerProperties, String topic, String resultTopic,
            TenantDirectory directory, TenantExporter exporter, ExportDestination destination,
            KafkaOperations<String, String> results, JsonMapper mapper, Clock clock,
            Function<Map<String, Object>, Consumer<String, String>> consumers) {
        this.consumers = Objects.requireNonNull(consumers, "consumers");
        this.exporter = Objects.requireNonNull(exporter, "exporter");
        Map<String, Object> properties = new HashMap<>(consumerProperties);
        properties.remove(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG);
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, exporter.service() + "-tenant-commands");
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
        properties.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, (int) EXPORT_MAX.toMillis());
        properties.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        this.consumerProperties = Map.copyOf(properties);
        this.topic = Objects.requireNonNull(topic, "topic");
        this.resultTopic = Objects.requireNonNull(resultTopic, "resultTopic");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.destination = destination;
        this.results = Objects.requireNonNull(results, "results");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Started by the watch, never by the context. */
    @Override
    public boolean isAutoStartup() {
        return false;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        stopped = new CountDownLatch(1);
        if (destination == null) {
            log.warn("Tenant commands: no export destination is set, export commands are answered failed");
        }
        thread = Thread.ofPlatform().name(THREAD_NAME).daemon().start(this::run);
    }

    /** Takes no new command, and waits for the one being answered (at most 30 s). */
    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        stopped.countDown();
        Thread reading = thread;
        if (reading != null && reading != Thread.currentThread()) {
            try {
                if (!reading.join(Duration.ofSeconds(STOP_WAIT_SECONDS))) {
                    log.warn("Tenant commands: an export was still running as the watch ended");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /**
     * The reading thread. An {@link Error} ends it: the listener says so once, by the error's class (D17), and no longer
     * reports itself running; the error is not rethrown, so no default handler prints its message.
     */
    private void run() {
        try {
            readUntilStopped();
        } catch (Error e) {
            running.set(false);
            stopped.countDown();
            log.error("Tenant commands stopped: error={}", e.getClass().getSimpleName());
        }
    }

    private void readUntilStopped() {
        while (running.get()) {
            try (Consumer<String, String> consumer = consumers.apply(consumerProperties)) {
                consumer.subscribe(List.of(topic));
                while (running.get()) {
                    for (ConsumerRecord<String, String> record : consumer.poll(POLL)) {
                        if (!taken(record)) {
                            break;
                        }
                        consumer.commitSync(Map.of(new TopicPartition(record.topic(), record.partition()),
                                new OffsetAndMetadata(record.offset() + 1)));
                    }
                }
            } catch (RuntimeException e) {
                if (running.get()) {
                    log.warn("Tenant commands read failed, trying again: error={}", e.getClass().getSimpleName());
                    pause();
                }
            }
        }
    }

    /** Answers or ignores one record; false when its answer was not published (the watch ended), so it stays uncommitted. */
    private boolean taken(ConsumerRecord<String, String> record) {
        Command command = read(record.value());
        if (command == null) {
            log.warn("Tenant command unreadable, ignored: partition={}, offset={}", record.partition(), record.offset());
            return true;
        }
        if (!EXPORT.equals(command.kind())
                || TenantExporter.placement(directory, command.tenantId(), exporter.context()).isEmpty()) {
            log.debug("Tenant command not for this service, ignored: tenant={}, commandId={}", command.tenantId(),
                    command.commandId());
            return true;
        }
        return reported(export(command));
    }

    private TenantCommandResult export(Command command) {
        long start = System.nanoTime();
        try {
            if (destination == null) {
                throw new ExportDestination.MissingDestinationException();
            }
            TenantExporter.Exported exported = exporter.export(command.tenantId(), command.commandId(), destination);
            log.info("Tenant command answered: tenant={}, kind=export, commandId={}, status=succeeded, bytes={}, ms={}",
                    command.tenantId(), command.commandId(), exported.bytes(), millisSince(start));
            return TenantCommandResult.exported(command.commandId(), command.tenantId(), exporter.service(),
                    exporter.context(), exported, clock.instant());
        } catch (RuntimeException e) {
            String error = TenantExporter.errorOf(e);
            log.info("Tenant command answered: tenant={}, kind=export, commandId={}, status=failed, ms={}, error={}",
                    command.tenantId(), command.commandId(), millisSince(start), error);
            return TenantCommandResult.failed(command.commandId(), command.tenantId(), EXPORT, exporter.service(),
                    exporter.context(), error, clock.instant());
        }
    }

    /** Publishes the result, again every 10 s while it fails; false when the watch ended first. */
    private boolean reported(TenantCommandResult result) {
        while (true) {
            try {
                TenantMigrationReporter.publish(results, resultTopic, result.tenantId(), result.service(),
                        result.toEventJson(mapper));
                return true;
            } catch (TenantMigrationReporter.ReportFailedException e) {
                log.warn("Tenant command result not reported: tenant={}, commandId={}, error={}", result.tenantId(),
                        result.commandId(), (e.getCause() == null ? e : e.getCause()).getClass().getSimpleName());
            }
            try {
                if (stopped.await(REPORT_RETRY_MILLIS, TimeUnit.MILLISECONDS)) {
                    log.warn("Tenant command result not reported as the watch ended: tenant={}, commandId={}",
                            result.tenantId(), result.commandId());
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** The command a value holds; null when it is none: unreadable JSON, a missing id, a slug out of its form. */
    private Command read(String value) {
        if (value == null) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(value);
            JsonNode commandId = root.path("commandId");
            JsonNode tenantId = root.path("tenantId");
            JsonNode kind = root.path("kind");
            if (!commandId.isString() || !tenantId.isString() || !kind.isString()
                    || !SLUG.matcher(tenantId.asString()).matches()) {
                return null;
            }
            return new Command(UUID.fromString(commandId.asString()), tenantId.asString(), kind.asString());
        } catch (JacksonException | IllegalArgumentException e) {
            return null;
        }
    }

    private void pause() {
        try {
            stopped.await(RETRY_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running.set(false);
        }
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
