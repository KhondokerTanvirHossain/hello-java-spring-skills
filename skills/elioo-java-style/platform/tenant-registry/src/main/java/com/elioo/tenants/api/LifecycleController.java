package com.elioo.tenants.api;

import java.util.Map;

import jakarta.validation.Valid;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.tenants.console.Actors;
import com.elioo.tenants.core.response.ApiResponse;
import com.elioo.tenants.tenant.TenantChange;

/**
 * The tenant's lifecycle (T§5.6): suspend, resume, offboard, retry a failed step, and write every tenant to
 * {@code platform.tenant.v1} again. Behind the role platform-admin.
 */
@RestController
@RequestMapping("/api/tenants")
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class LifecycleController {

    private final TenantChange change;
    private final TenantDetails details;

    LifecycleController(TenantChange change, TenantDetails details) {
        this.change = change;
        this.details = details;
    }

    @PostMapping("/{id}/suspend")
    ApiResponse<TenantView> suspend(@PathVariable String id, @Valid @RequestBody Reason reason, @AuthenticationPrincipal Jwt who) {
        return ApiResponse.ok(TenantView.of(change.suspend(id, reason.reason(), Actors.of(who))), "Tenant suspended");
    }

    @PostMapping("/{id}/resume")
    ApiResponse<TenantView> resume(@PathVariable String id, @AuthenticationPrincipal Jwt who) {
        return ApiResponse.ok(TenantView.of(change.resume(id, Actors.of(who))), "Tenant resumed");
    }

    @PostMapping("/{id}/offboard")
    ApiResponse<TenantView> offboard(@PathVariable String id, @AuthenticationPrincipal Jwt who) {
        return ApiResponse.ok(TenantView.of(change.offboard(id, Actors.of(who))), "Tenant offboarding");
    }

    @PostMapping("/{id}/retry")
    ApiResponse<TenantDetail> retry(@PathVariable String id, @AuthenticationPrincipal Jwt who) {
        change.retry(id, Actors.of(who));
        return ApiResponse.ok(details.of(id), "Failed steps will run again");
    }

    @PostMapping("/republish")
    ApiResponse<Map<String, Integer>> republish() {
        return ApiResponse.ok(Map.of("count", change.republish()), "Tenants republished");
    }
}
