package com.elioo.appointment.core.audit;

import com.elioo.appointment.core.messaging.MessagingProperties;

/**
 * Refuses start-up when audit is on and messaging is off (P46): an audit event rides the outbox,
 * and with messaging off nothing would ever reach the audit service, a trail that looks kept and
 * is not. A service that wants audit turns both on.
 */
public final class AuditStartupCheck {

    public AuditStartupCheck(AuditProperties audit, MessagingProperties messaging) {
        if (audit.enabled() && !messaging.enabled()) {
            throw new IllegalStateException("elioo.audit.enabled=true needs elioo.messaging.enabled=true: "
                    + "audit events are sent through the outbox, so with messaging off no event would leave "
                    + "this service. Turn on elioo.messaging.enabled, or turn off elioo.audit.enabled.");
        }
    }
}
