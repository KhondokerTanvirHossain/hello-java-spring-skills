package com.elioo.appointment.core.tenancy;

import org.springframework.context.SmartLifecycle;

/** Fills the {@link TenantDirectory} and marks it caught up (R2): {@link KafkaTenantSource} or {@link FileTenantSource}. */
public interface TenantSource extends SmartLifecycle {

    /** Starts before the web server and the listeners, and stops after them: the directory is read before traffic is let in. */
    @Override
    default int getPhase() {
        return 0;
    }
}
