package com.elioo.sample.vitalsign.application.service;

import org.springframework.stereotype.Service;

import com.elioo.sample.core.audit.AuditOutbox;

/**
 * Violation: a use case records audit events itself. The audit trail is written by the outbound
 * messaging adapters only, in the write's transaction (P46).
 */
@Service
public class AuditShortcut {

    private final AuditOutbox audit;

    public AuditShortcut(AuditOutbox audit) {
        this.audit = audit;
    }

    public AuditOutbox outbox() {
        return audit;
    }
}
