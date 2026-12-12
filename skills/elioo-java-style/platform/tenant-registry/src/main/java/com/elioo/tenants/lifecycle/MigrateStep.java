package com.elioo.tenants.lifecycle;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.messaging.MigrationReport;
import com.elioo.tenants.messaging.MigrationReports;
import com.elioo.tenants.tenant.Placement;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantEvents;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Provisioning step "migrate" (T§5.4, T§5.6 step 3, R2, R3): publishes the tenant as {@code provisioning}, which is how every
 * service's migrator is asked, and waits until each of them has reported on each context it uses. Each attempt publishes
 * once (the detail {@code {"publishedAttempt": n}}); a retry publishes again.
 *
 * <p>A report counts when its {@code at} is on or after the start of the attempt, or when the registry received it after
 * the start and its {@code at} is at most {@link #CLOCK_SKEW} before it: {@code at} is the migrator's clock and the start
 * is the registry's, so a migrator whose clock is a little behind still settles the attempt it answered. A report of an
 * earlier attempt (received before this one began), or a late or repeated one, never settles this one. Any failed report
 * fails the step; when every report is a success the step is done; past the timeout it fails naming who has not reported.
 */
public class MigrateStep implements LifecycleStep {

    private static final String PUBLISHED = "publishedAttempt";
    /**
     * How far behind the registry's clock a migrator's may be: hosts kept by NTP differ by milliseconds, and 30 s is far
     * shorter than the time between two attempts, which a person starts.
     */
    static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    private final TenantEvents events;
    private final MigrationReports reports;
    private final RegistryProperties settings;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public MigrateStep(TenantEvents events, MigrationReports reports, RegistryProperties settings, TransactionTemplate tx,
            Clock clock) {
        this.events = events;
        this.reports = reports;
        this.settings = settings;
        this.tx = tx;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "migrate";
    }

    @Override
    public Process process() {
        return Process.PROVISION;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        int published = run.detail() != null && run.detail().has(PUBLISHED) ? run.detail().get(PUBLISHED).asInt() : 0;
        if (published < run.attempt()) {
            tx.executeWithoutResult(status -> events.published(tenant));
        }
        ObjectNode detail = mapper.createObjectNode().put(PUBLISHED, Math.max(published, run.attempt()));

        List<MigrationReport> counted = reports.stored(tenant.id()).stream()
                .filter(stored -> counts(stored, run.attemptStartedAt())).map(MigrationReports.Stored::report).toList();
        List<String> missing = new ArrayList<>();
        for (String expected : expected(tenant, settings)) {
            String[] parts = expected.split("/", 2);
            MigrationReport report = counted.stream()
                    .filter(r -> r.service().equals(parts[0]) && r.context().equals(parts[1])).findFirst().orElse(null);
            if (report == null) {
                missing.add(expected);
            } else if (report.failed()) {
                throw new StepFailedException("migration failed: " + expected + ": " + report.error());
            }
        }
        if (missing.isEmpty()) {
            return new StepResult.Done(detail);
        }
        String waitingFor = "waiting for: " + String.join(", ", missing);
        Instant now = clock.instant();
        if (now.isAfter(run.attemptStartedAt().plus(settings.migrationTimeout()))) {
            throw new StepFailedException("timed out " + waitingFor);
        }
        return new StepResult.Waiting(now.plus(settings.stepPoll()), waitingFor, detail);
    }

    /** True when the stored report answers the attempt that began at {@code attemptStartedAt}. */
    static boolean counts(MigrationReports.Stored stored, Instant attemptStartedAt) {
        Instant at = stored.report().at();
        return !at.isBefore(attemptStartedAt)
                || (!stored.receivedAt().isBefore(attemptStartedAt) && !at.isBefore(attemptStartedAt.minus(CLOCK_SKEW)));
    }

    /** Each service of each context the tenant has a schema in, as {@code service/context}. */
    static List<String> expected(Tenant tenant, RegistryProperties settings) {
        List<String> expected = new ArrayList<>();
        for (Map.Entry<String, Placement> placement : tenant.placements().entrySet()) {
            RegistryProperties.Context context = settings.contexts().get(placement.getKey());
            if (context == null) {
                throw new StepFailedException("context " + placement.getKey() + " is not configured");
            }
            expected.addAll(context.services().stream().map(service -> service + "/" + placement.getKey())
                    .collect(Collectors.toList()));
        }
        return expected;
    }
}
