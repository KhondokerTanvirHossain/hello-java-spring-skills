package com.elioo.tenants.messaging;

import java.time.Clock;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantStore;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads the migrators' reports from {@code platform.tenant-migration.v1}, one at a time, in the group {@code tenant-registry}
 * (R3). Each report is kept when it is newer than the stored one ({@link MigrationReports}); the {@code migrate} step reads
 * them from there. A {@code failed} report that is kept suspends an {@code active} tenant, with the reason
 * {@code migration failed: <service>/<context>}, in the same transaction ({@link TenantChange#suspendIfActive}). Nothing resumes a tenant: a success after it
 * changes the stored report only.
 *
 * <ul>
 *   <li>a value that is no report is logged as one WARN with its topic, partition and offset (never the value), counted
 *       in {@code registry.reports.invalid} and skipped; there is no dead-letter topic;</li>
 *   <li>a report of a tenant the registry does not know is skipped with a DEBUG line: it may come from a tenant
 *       the registry never had, and the contract has no place for it.</li>
 * </ul>
 * A report whose write fails goes to the container's error handler ({@link ListenerErrors}): it waits for a database
 * that is away, without limit, and is skipped (logged, counted in {@code registry.listener.skipped}) only when it fails
 * 3 times for another reason.
 */
@Slf4j
public class MigrationReportListener {

    static final String ACTOR = "system:migrator";
    private static final String INVALID = "registry.reports.invalid";

    private final MigrationReports reports;
    private final TenantStore tenants;
    private final TenantChange change;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;
    private final Clock clock;

    public MigrationReportListener(MigrationReports reports, TenantStore tenants, TenantChange change, TransactionTemplate tx,
            MeterRegistry meters, Clock clock) {
        this.reports = reports;
        this.tenants = tenants;
        this.change = change;
        this.tx = tx;
        this.meters = meters;
        this.clock = clock;
    }

    // Strings, whatever the container's defaults: the migrators' reports are JSON text. The group is
    // spring.kafka.consumer.group-id, which application.properties sets to tenant-registry.
    @KafkaListener(topics = MigrationReport.TOPIC, groupId = "${spring.kafka.consumer.group-id}",
            containerFactory = "registryListenerContainerFactory", properties = {
        "key.deserializer=org.apache.kafka.common.serialization.StringDeserializer",
        "value.deserializer=org.apache.kafka.common.serialization.StringDeserializer"})
    public void onReport(ConsumerRecord<String, String> record) {
        MigrationReport report;
        try {
            report = MigrationReport.parse(record.value());
        } catch (IllegalArgumentException e) {
            log.warn("Migration report skipped as unreadable: topic={} partition={} offset={}", record.topic(),
                    record.partition(), record.offset());
            meters.counter(INVALID).increment();
            return;
        }
        tx.executeWithoutResult(status -> keep(report));
    }

    private void keep(MigrationReport report) {
        if (tenants.find(report.tenantId()).isEmpty()) {
            log.debug("Migration report skipped, the tenant is unknown: tenant={}", report.tenantId());
            return;
        }
        boolean kept = reports.upsert(report, clock.instant());
        if (kept && report.failed()) {
            // Decided under the tenant's row lock, and never an error: an active tenant is suspended; any other is left as it is
            // (a provisioning one is stopped by the activate step, which reads the stored report).
            change.suspendIfActive(report.tenantId(), "migration failed: " + report.service() + "/" + report.context(), ACTOR);
        }
    }
}
