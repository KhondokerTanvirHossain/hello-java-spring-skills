package com.elioo.flags.tenant;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.flags.audit.Actor;
import com.elioo.flags.core.util.exception.AppException;
import com.elioo.flags.core.validation.ErrorCode;
import com.elioo.flags.tenant.TenantOverrides.SetResult;

/**
 * The tenant registry's API (T§5.7, chain 3, tenant token): read, set and remove a tenant's route
 * overrides. A write is audited as {@code tenant-registry}. A bad slug, an unknown feature, a name
 * too long for its column or a body without {@code overrides} is 400 {@code FIELD_INVALID}, and
 * nothing is written. Removing a tenant is idempotent: 200 with {@code removed: 0} when none is left.
 */
@RestController
public class TenantOverridesController {

    private final TenantOverrides overrides;

    public TenantOverridesController(TenantOverrides overrides) {
        this.overrides = overrides;
    }

    /** {@code {"overrides":{"route.x":false}}}. */
    public record OverridesBody(Map<String, Boolean> overrides) {
    }

    @GetMapping("/flags/tenants/{slug}/overrides")
    public Map<String, Boolean> get(@PathVariable String slug) {
        return refusing(() -> overrides.get(slug));
    }

    @PutMapping(path = "/flags/tenants/{slug}/overrides", consumes = APPLICATION_JSON_VALUE)
    public SetResult put(@PathVariable String slug, @RequestBody OverridesBody body) {
        if (body == null || body.overrides() == null) {
            throw new AppException(ErrorCode.FIELD_INVALID, "overrides: must not be null");
        }
        return ScopedValue.where(Actor.BOUND, Actor.tenantRegistry())
                .call(() -> refusing(() -> overrides.set(slug, body.overrides())));
    }

    @DeleteMapping("/flags/tenants/{slug}")
    public Map<String, Integer> delete(@PathVariable String slug) {
        int removed = ScopedValue.where(Actor.BOUND, Actor.tenantRegistry())
                .call(() -> refusing(() -> overrides.removeAll(slug)));
        return Map.of("removed", removed);
    }

    private static <T> T refusing(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (IllegalArgumentException refused) {
            throw new AppException(ErrorCode.FIELD_INVALID, refused.getMessage());
        }
    }
}
