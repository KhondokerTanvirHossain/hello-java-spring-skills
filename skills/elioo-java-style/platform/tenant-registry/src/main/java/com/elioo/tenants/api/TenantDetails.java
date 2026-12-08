package com.elioo.tenants.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantStore;

/** Assembles a {@link TenantDetail} from the registry's stores. */
@Component
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class TenantDetails {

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
    TenantDetail of(String id) {
        return new TenantDetail(TenantView.of(store.get(id)), steps.of(id).stream().map(TenantDetail.StepView::of).toList(),
                results.of(id), history.of(id));
    }
}
