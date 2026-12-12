package com.elioo.tenants.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.TenantStore;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads the services' answers from {@code platform.tenant-command-result.v1}, one at a time, in the group
 * {@code tenant-registry} (R4). Each answer is kept in {@code registry.command_result} ({@link CommandResultStore#upsert}: a
 * succeeded answer is never replaced, otherwise the newest wins); the export and removal steps read them from there.
 *
 * <p>A value that is no result, or that is about a tenant the registry does not know, is logged as one WARN with its topic,
 * partition and offset (never the value), counted in {@code registry.results.invalid} and skipped, as a migration report is
 * (R3); there is no dead-letter topic. A result whose read or write fails on the database goes to the container's error
 * handler ({@link ListenerErrors}): it waits for a database that is away, without limit, and is skipped (logged, counted
 * in {@code registry.listener.skipped}) only when it fails 3 times for another reason.
 */
@Slf4j
public class CommandResultListener {

    private static final String INVALID = "registry.results.invalid";

    private final CommandResultStore results;
    private final TenantStore tenants;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    public CommandResultListener(CommandResultStore results, TenantStore tenants, TransactionTemplate tx, MeterRegistry meters) {
        this.results = results;
        this.tenants = tenants;
        this.tx = tx;
        this.meters = meters;
    }

    // Strings, whatever the container's defaults: the services' answers are JSON text. The group is
    // spring.kafka.consumer.group-id, which application.properties sets to tenant-registry.
    @KafkaListener(topics = CommandResult.TOPIC, groupId = "${spring.kafka.consumer.group-id}",
            containerFactory = "registryListenerContainerFactory", properties = {
        "key.deserializer=org.apache.kafka.common.serialization.StringDeserializer",
        "value.deserializer=org.apache.kafka.common.serialization.StringDeserializer"})
    public void onResult(ConsumerRecord<String, String> record) {
        CommandResult result;
        try {
            result = CommandResult.parse(record.value());
        } catch (IllegalArgumentException e) {
            skip("unreadable", record);
            return;
        }
        if (tenants.find(result.tenantId()).isEmpty()) {
            skip("about an unknown tenant", record);
            return;
        }
        tx.executeWithoutResult(status -> results.upsert(result));
    }

    private void skip(String why, ConsumerRecord<String, String> record) {
        log.warn("Command result skipped as {}: topic={} partition={} offset={}", why, record.topic(), record.partition(), record.offset());
        meters.counter(INVALID).increment();
    }
}
