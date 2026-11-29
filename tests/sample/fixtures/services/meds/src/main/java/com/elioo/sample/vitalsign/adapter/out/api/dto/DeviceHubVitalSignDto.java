package com.elioo.sample.vitalsign.adapter.out.api.dto;

import java.math.BigDecimal;
import java.util.UUID;

import com.elioo.sample.vitalsign.domain.VitalSign;
import com.elioo.sample.vitalsign.domain.VitalSignType;

/** Sample fixture: the remote service's shape, mapped to the domain at the edge through its factory. */
public record DeviceHubVitalSignDto(String patientId, String type, BigDecimal value) {

    public VitalSign toDomain() {
        return VitalSign.create(UUID.fromString(patientId), VitalSignType.valueOf(type), value);
    }
}
