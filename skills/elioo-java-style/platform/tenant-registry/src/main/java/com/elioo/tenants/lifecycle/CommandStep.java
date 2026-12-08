package com.elioo.tenants.lifecycle;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.messaging.TenantCommands;
import com.elioo.tenants.tenant.CommandResultRow;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.Tenant;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the offboarding steps that send a command and wait for its answers share (R4). Each attempt of a step sends one
 * command, with a new command id, and keeps it in the step's detail ({@code commandId}, {@code attempt}, {@code sentAt}); a run
 * of the same attempt finds it there and sends nothing. The answers are the stored results of that command: a failed one fails
 * the step, naming the service and context; when every expected answer has succeeded the step is done; past
 * {@code export-timeout} after the command was sent it fails, naming who has not answered.
 */
abstract class CommandStep implements LifecycleStep {

    private static final String COMMAND_ID = "commandId";
    private static final String ATTEMPT = "attempt";
    private static final String SENT_AT = "sentAt";

    private final TenantCommands commands;
    private final CommandResultStore results;
    private final StepStore steps;
    private final RegistryProperties settings;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final JsonMapper mapper = JsonMapper.builder().build();

    CommandStep(TenantCommands commands, CommandResultStore results, StepStore steps, RegistryProperties settings,
            TransactionTemplate tx, Clock clock) {
        this.commands = commands;
        this.results = results;
        this.steps = steps;
        this.settings = settings;
        this.tx = tx;
        this.clock = clock;
    }

    /** The registry's settings. */
    protected final RegistryProperties settings() {
        return settings;
    }

    /** The clock. */
    protected final Clock clock() {
        return clock;
    }

    /**
     * True when the migrate step is known never to have begun: the tenant was offboarded before its first publication, so no
     * service holds data to export. A missing step row is not proof; it counts as reached. The audit service is not covered:
     * it may hold records and must always be asked to remove them.
     */
    protected final boolean neverReachedItsServices(Tenant tenant) {
        return steps.find(tenant.id(), Process.PROVISION, "migrate").map(row -> row.attempt() == 0).orElse(false);
    }

    /**
     * Sends the attempt's command (once) and looks at its answers.
     *
     * @param kind     the command's kind
     * @param expected who must answer, as {@code service/context}
     * @param what     the step's work in words, for the failure text
     */
    protected final StepResult exchange(Tenant tenant, StepRun run, String kind, List<String> expected, String what) {
        UUID commandId;
        Instant sentAt;
        JsonNode detail = run.detail();
        if (detail != null && detail.has(COMMAND_ID) && detail.path(ATTEMPT).asInt() == run.attempt()) {
            commandId = UUID.fromString(detail.get(COMMAND_ID).asString());
            sentAt = Instant.parse(detail.get(SENT_AT).asString());
        } else {
            commandId = tx.execute(status -> commands.send(tenant.id(), kind));
            sentAt = clock.instant();
        }
        ObjectNode kept = mapper.createObjectNode().put(COMMAND_ID, commandId.toString()).put(ATTEMPT, run.attempt())
                .put(SENT_AT, sentAt.toString());

        List<CommandResultRow> answers = results.ofCommand(commandId);
        List<String> missing = new ArrayList<>();
        for (String who : expected) {
            String[] parts = who.split("/", 2);
            CommandResultRow answer = answers.stream()
                    .filter(row -> row.service().equals(parts[0]) && row.context().equals(parts[1])).findFirst().orElse(null);
            if (answer == null) {
                missing.add(who);
            } else if (!"succeeded".equals(answer.status())) {
                throw new StepFailedException(what + " failed: " + who + ": " + answer.error());
            }
        }
        if (missing.isEmpty()) {
            return new StepResult.Done(kept);
        }
        String waitingFor = "waiting for: " + String.join(", ", missing);
        Instant now = clock.instant();
        if (now.isAfter(sentAt.plus(settings.exportTimeout()))) {
            throw new StepFailedException("timed out " + waitingFor);
        }
        return new StepResult.Waiting(now.plus(settings.stepPoll()), waitingFor, kept);
    }
}
