package com.elioo.sample.vitalsign.application.service;

import java.math.BigDecimal;
import java.util.UUID;

import com.elioo.sample.core.util.Ids;
import com.elioo.sample.vitalsign.domain.VitalSign;
import com.elioo.sample.vitalsign.domain.VitalSignType;

/** Violation: builds a domain object through restore(…), skipping the rule in create(…) (accepted: P22). */
public final class VitalSignShortcut {

    private VitalSignShortcut() {
    }

    public static VitalSign invalidPulse(UUID patientId) {
        return VitalSign.restore(Ids.newId(), patientId, VitalSignType.EXAMPLE, new BigDecimal("-40"),
                null, null, null, null, null);
    }
}
