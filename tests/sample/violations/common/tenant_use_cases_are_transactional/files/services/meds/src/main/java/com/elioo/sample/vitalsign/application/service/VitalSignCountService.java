package com.elioo.sample.vitalsign.application.service;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

/**
 * Violation (P51, R12): a public read of an application service with no transaction. Under tenancy only a tenant
 * transaction sets the tenant's schema and role, so the read would run in no_tenant.
 */
@Service
public class VitalSignCountService {

    public int count(List<UUID> ids) {
        return ids.size();
    }
}
