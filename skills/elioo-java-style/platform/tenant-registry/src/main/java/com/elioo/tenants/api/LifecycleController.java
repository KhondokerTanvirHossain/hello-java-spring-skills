package com.elioo.tenants.api;

import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.validation.Valid;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.tenants.console.Actors;
import com.elioo.tenants.core.response.ApiResponse;
import com.elioo.tenants.identity.Credentials;
import com.elioo.tenants.tenant.TenantChange;

/**
 * The tenant's lifecycle (T§5.6): suspend, resume, offboard, confirm a hand-over, skip a failed export, retry a failed step,
 * and write every tenant to {@code platform.tenant.v1} again. Behind the role platform-admin.
 */
@RestController
@RequestMapping("/api/tenants")
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class LifecycleController {

    private final TenantChange change;
    private final TenantDetails details;
    private final Credentials credentials;

    LifecycleController(TenantChange change, TenantDetails details, Credentials credentials) {
        this.change = change;
        this.details = details;
        this.credentials = credentials;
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

    /** Confirms that the export was handed over: 409 unless the {@code handover} step is waiting. */
    @PostMapping("/{id}/handover")
    ApiResponse<TenantDetail> handover(@PathVariable String id, @Valid @RequestBody(required = false) Handover handover,
            @AuthenticationPrincipal Jwt who) {
        change.handOver(id, handover == null ? null : handover.note(), Actors.of(who));
        return ApiResponse.ok(details.of(id), "Hand-over recorded");
    }

    /**
     * Gives up on a failed export: 409 unless the offboarding's {@code export} step has failed. The step is skipped with the
     * reason, the history records who and why, and the removal goes on without a hand-over.
     */
    @PostMapping("/{id}/export/skip")
    ApiResponse<TenantDetail> skipExport(@PathVariable String id, @Valid @RequestBody Reason reason, @AuthenticationPrincipal Jwt who) {
        change.skipExport(id, reason.reason(), Actors.of(who));
        return ApiResponse.ok(details.of(id), "Export skipped");
    }

    @PostMapping("/{id}/retry")
    ApiResponse<TenantDetail> retry(@PathVariable String id, @AuthenticationPrincipal Jwt who) {
        change.retry(id, Actors.of(who));
        return ApiResponse.ok(details.of(id), "Failed steps will run again");
    }

    /**
     * Gives the tenant's API client a new secret and returns it, once. The old one stops working. The answer is never
     * cached, and nothing keeps the secret.
     */
    @PostMapping("/{id}/credential")
    ResponseEntity<ApiResponse<Map<String, String>>> credential(@PathVariable String id, @AuthenticationPrincipal Jwt who) {
        String secret = credentials.issueApiClientSecret(id, Actors.of(who));
        Map<String, String> data = new LinkedHashMap<>();
        data.put("clientId", "api-" + id);
        data.put("clientSecret", secret);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(data, "API client secret issued"));
    }

    /**
     * Gives the first admin a new temporary password and returns it, once; the admin changes it at the next sign-in. The
     * answer is never cached, and nothing keeps the password.
     */
    @PostMapping("/{id}/first-admin/password")
    ResponseEntity<ApiResponse<Map<String, String>>> firstAdminPassword(@PathVariable String id, @AuthenticationPrincipal Jwt who) {
        String password = credentials.resetFirstAdminPassword(id, Actors.of(who));
        Map<String, String> data = new LinkedHashMap<>();
        data.put("username", credentials.firstAdminUsername(id));
        data.put("temporaryPassword", password);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(data, "Temporary password issued"));
    }

    @PostMapping("/republish")
    ApiResponse<Map<String, Integer>> republish() {
        return ApiResponse.ok(Map.of("count", change.republish()), "Tenants republished");
    }
}
