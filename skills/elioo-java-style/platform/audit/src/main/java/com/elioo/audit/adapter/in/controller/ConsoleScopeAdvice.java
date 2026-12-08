package com.elioo.audit.adapter.in.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

import com.elioo.audit.console.AuditSearch;
import com.elioo.audit.console.ConsoleScope;

/**
 * What every console page shows of whose rows it holds (R8), in tenancy mode only: {@code scopeLabel} (the page's
 * header: the user's tenant, none, or the platform auditor) and {@code tenantPicker}, true for the platform-auditor,
 * whose search forms then have a tenant field. With tenancy off neither is set, and the pages are as they were.
 */
@ControllerAdvice(basePackages = "com.elioo.audit.adapter.in.controller")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ConsoleScopeAdvice {

    private final boolean tenancy;

    public ConsoleScopeAdvice(@Value("${elioo.audit.tenancy.enabled:false}") boolean tenancy) {
        this.tenancy = tenancy;
    }

    @ModelAttribute
    public void scope(Authentication authentication, Model model) {
        if (!tenancy || authentication == null) {
            return;
        }
        ConsoleScope scope = ConsoleScope.of(authentication, true);
        String label = scope.platform() ? "Platform auditor"
                : "Tenant: " + (AuditSearch.NO_TENANT.equals(scope.tenantId()) ? "none" : scope.tenantId());
        model.addAttribute("scopeLabel", label);
        model.addAttribute("tenantPicker", scope.platform());
        model.addAttribute("platformPages", scope.platform());
    }
}
