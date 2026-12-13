package com.elioo.tenants.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.CommandResultStore.SentCommand;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads the services' answers from {@code platform.tenant-command-result.v1}, one at a time, in the group
 * {@code tenant-registry} (R4). Each answer is kept in {@code registry.command_result} ({@link CommandResultStore#upsert}: a
 * succeeded answer is never replaced, otherwise the newest wins); the export and removal steps read them from there.
 *
 * <p>An answer is bound to its command: the registry looks the command up ({@code registry.tenant_command}) and keeps the
 * answer only when the registry sent that command about the answer's tenant and of the answer's kind. A value that is no
 * result, an answer to a command the registry never sent, and one whose tenant or kind is not its command's are each logged
 * as one WARN with its topic, partition and offset (never the value; the command id with the tenants and kinds for a
 * mismatch), counted in {@code registry.results.invalid} and skipped, as a migration report is (R3); there is no dead-letter
 * topic. So an answer that names another tenant neither settles the command nor shows on that tenant's page. A result whose read or write fails on the database goes to the container's error
 * handler ({@link ListenerErrors}): it waits for a database that is away, without limit, and is skipped (logged, counted
 * in {@code registry.listener.skipped}) only when it fails 3 times for another reason.
 */
@Slf4j
public class CommandResultListener {

    private static final String INVALID = "registry.results.invalid";

    private final CommandResultStore results;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    public CommandResultListener(CommandResultStore results, TransactionTemplate tx, MeterRegistry meters) {
        this.results = results;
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
        tx.executeWithoutResult(status -> keep(result, record));
    }

    private void keep(CommandResult result, ConsumerRecord<String, String> record) {
        SentCommand command = results.command(result.commandId()).orElse(null);
        if (command == null) {
            skip("an answer to a command the registry never sent", record);
            return;
        }
        if (!command.tenantId().equals(result.tenantId()) || !command.kind().equals(result.kind())) {
            log.warn("Command result refused, its tenant or kind is not its command's: topic={} partition={} offset={} command={}"
                    + " commandTenant={} commandKind={} resultTenant={} resultKind={}", record.topic(), record.partition(),
                    record.offset(), result.commandId(), command.tenantId(), command.kind(), result.tenantId(), result.kind());
            meters.counter(INVALID).increment();
            return;
        }
        results.upsert(result);
    }

    private void skip(String why, ConsumerRecord<String, String> record) {
        log.warn("Command result skipped as {}: topic={} partition={} offset={}", why, record.topic(), record.partition(), record.offset());
        meters.counter(INVALID).increment();
    }
}
