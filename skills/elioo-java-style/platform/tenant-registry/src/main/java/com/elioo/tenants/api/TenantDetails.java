package com.elioo.tenants.api;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepRow;
import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.tenant.CommandResultRow;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantStore;

import tools.jackson.databind.JsonNode;

/** Assembles a {@link TenantDetail} from the registry's stores, for the API and the console. */
@Component
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
public class TenantDetails {

    private static final String EXPORT = "export";

    private final TenantStore store;
    private final StepStore steps;
    private final CommandResultStore results;
    private final TenantHistory history;

    TenantDetails(TenantStore store, StepStore steps, CommandResultStore results, TenantHistory history) {
        this.store = store;
        this.steps = steps;
        this.results = results;
        this.history = history;
    }

    /**
     * @throws com.elioo.tenants.core.util.exception.AppException {@code NOT_FOUND}
     */
    public TenantDetail of(String id) {
        TenantView tenant = TenantView.of(store.get(id));
        return new TenantDetail(tenant.status(), tenant, steps.of(id).stream().map(TenantDetail.StepView::of).toList(),
                currentExports(id), history.of(id));
    }

    /**
     * The answers to the export command the {@code export} step sent in its current attempt (R6: what is handed over). Not
     * the answers of earlier attempts, of other commands or of the audit removal. Nothing before the step sent a command.
     */
    private List<CommandResultRow> currentExports(String id) {
        return steps.find(id, Process.OFFBOARD, EXPORT).map(StepRow::detail).filter(detail -> detail != null && detail.hasNonNull("commandId"))
                .map(this::answersTo).orElse(List.of());
    }

    private List<CommandResultRow> answersTo(JsonNode detail) {
        try {
            return results.ofCommand(UUID.fromString(detail.get("commandId").asString())).stream()
                    .filter(row -> EXPORT.equals(row.kind())).toList();
        } catch (IllegalArgumentException e) {
            return List.of();
        }
    }
}
