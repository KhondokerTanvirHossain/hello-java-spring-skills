package com.elioo.tenants.api;

import java.net.URI;
import java.time.Clock;
import java.util.List;

import jakarta.validation.Valid;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.console.Actors;
import com.elioo.tenants.core.response.ApiResponse;
import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;
import com.elioo.tenants.tenant.NewTenantRequest;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantPatch;
import com.elioo.tenants.tenant.TenantStatus;
import com.elioo.tenants.tenant.TenantStore;

/**
 * The tenants (T§5.5): create, list, show, change, and move a context's placement. Behind the role platform-admin
 * ({@code SecurityConfig}). Answers in the kit's envelope; a rule broken is 400 naming fields, a status that does not
 * allow the call is 409.
 */
@RestController
@RequestMapping("/api/tenants")
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class TenantController {

    private final TenantStore store;
    private final TenantChange change;
    private final TenantDetails details;
    private final RegistryProperties settings;
    private final Clock clock;

    TenantController(TenantStore store, TenantChange change, TenantDetails details, RegistryProperties settings, Clock clock) {
        this.store = store;
        this.change = change;
        this.details = details;
        this.settings = settings;
        this.clock = clock;
    }

    @PostMapping
    ResponseEntity<ApiResponse<TenantView>> create(@RequestBody NewTenantRequest request, @AuthenticationPrincipal Jwt who) {
        Tenant created = change.create(request.toTenant(settings, clock), Actors.of(who));
        return ResponseEntity.created(URI.create("/api/tenants/" + created.id()))
                .body(ApiResponse.created(TenantView.of(created), "Tenant created"));
    }

    @GetMapping
    ApiResponse<List<TenantView>> list(@RequestParam(required = false) String status) {
        TenantStatus wanted = null;
        if (status != null) {
            try {
                wanted = TenantStatus.of(status);
            } catch (IllegalArgumentException e) {
                throw new AppException(ErrorCode.FIELD_INVALID, "status: not a tenant status");
            }
        }
        return ApiResponse.ok(store.list(wanted).stream().map(TenantView::of).toList(), "Tenants");
    }

    @GetMapping("/{id}")
    ApiResponse<TenantDetail> get(@PathVariable String id) {
        return ApiResponse.ok(details.of(id), "Tenant");
    }

    @PatchMapping("/{id}")
    ApiResponse<TenantView> update(@PathVariable String id, @RequestBody TenantPatch patch, @AuthenticationPrincipal Jwt who) {
        TenantChange.Updated updated = change.update(id, patch, Actors.of(who));
        String message = updated.warning() == null ? "Tenant changed"
                : "Tenant changed; hosts stored; the identity provider was not updated: " + updated.warning();
        return ApiResponse.ok(TenantView.of(updated.tenant()), message);
    }

    @PutMapping("/{id}/placements/{context}")
    ApiResponse<TenantView> move(@PathVariable String id, @PathVariable String context, @Valid @RequestBody Move move,
            @AuthenticationPrincipal Jwt who) {
        return ApiResponse.ok(TenantView.of(change.place(id, context, move.database(), Actors.of(who))), "Placement moved");
    }
}
