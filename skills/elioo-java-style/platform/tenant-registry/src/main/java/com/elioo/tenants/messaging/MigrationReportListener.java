package com.elioo.tenants.messaging;

import java.time.Clock;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantStatus;
import com.elioo.tenants.tenant.TenantStore;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads the migrators' reports from {@code platform.tenant-migration.v1}, one at a time, in the group {@code tenant-registry}
 * (R3). Each report is kept when it is newer than the stored one ({@link MigrationReports}); the {@code migrate} step reads
 * them from there. A {@code failed} report that is kept suspends an {@code active} tenant, with the reason
 * {@code migration failed: <service>/<context>}, in the same transaction. Nothing resumes a tenant: a success after it
 * changes the stored report only.
 *
 * <ul>
 *   <li>a value that is no report is logged as one WARN with its topic, partition and offset (never the value), counted
 *       in {@code registry.reports.invalid} and skipped; there is no dead-letter topic;</li>
 *   <li>a report of a tenant the registry does not know is skipped with a DEBUG line: it may come from a tenant
 *       the registry never had, and the contract has no place for it.</li>
 * </ul>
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
        try {
            tx.executeWithoutResult(status -> keep(report));
        } catch (AppException e) {
            // The tenant moved on between the read and the change (for example, it is being offboarded): nothing to suspend.
            log.warn("Migration report of tenant {} kept no change: {}", report.tenantId(), e.getMessage());
        }
    }

    private void keep(MigrationReport report) {
        Tenant tenant = tenants.find(report.tenantId()).orElse(null);
        if (tenant == null) {
            log.debug("Migration report skipped, the tenant is unknown: tenant={}", report.tenantId());
            return;
        }
        boolean kept = reports.upsert(report, clock.instant());
        if (kept && report.failed() && tenant.status() == TenantStatus.ACTIVE) {
            change.moveTo(tenant.id(), TenantStatus.SUSPENDED, "migration failed: " + report.service() + "/" + report.context(), ACTOR);
        }
    }
}
