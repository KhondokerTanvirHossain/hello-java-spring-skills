package com.elioo.tenants.api;

import java.time.Instant;
import java.util.List;

import com.elioo.tenants.lifecycle.StepRow;
import com.elioo.tenants.tenant.CommandResultRow;
import com.elioo.tenants.tenant.TenantHistory.HistoryRow;
import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.JsonNode;

/**
 * One tenant in full: its status (the same as {@code tenant.status}, where every other answer of the API has it), its record, the steps of its processes, the answers its commands got (exports), and what was
 * done to it.
 */
public record TenantDetail(String status, TenantView tenant, List<StepView> steps, List<CommandResultRow> exports, List<HistoryRow> history) {

    /** One step, its process and state by their database names. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StepView(String process, String step, int position, String state, int attempt, Instant attemptStartedAt,
            Instant finishedAt, Instant waitingUntil, String waitingReason, String error, JsonNode detail) {

        static StepView of(StepRow row) {
            return new StepView(row.process().json(), row.step(), row.position(), row.state().json(), row.attempt(),
                    row.attemptStartedAt(), row.finishedAt(), row.waitingUntil(), row.waitingReason(), row.error(), row.detail());
        }
    }
}
