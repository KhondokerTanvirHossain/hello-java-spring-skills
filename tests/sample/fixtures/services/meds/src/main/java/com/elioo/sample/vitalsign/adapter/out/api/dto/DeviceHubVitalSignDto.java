package com.elioo.sample.vitalsign.adapter.out.api.dto;

import java.math.BigDecimal;

import com.elioo.sample.vitalsign.domain.VitalSign;
import com.elioo.sample.vitalsign.domain.VitalSignType;

import lombok.Data;

/** Sample fixture: the remote service's shape, mapped to the domain at the edge. */
@Data
public class DeviceHubVitalSignDto {

    private String patientId;
    private String type;
    private BigDecimal value;

    public VitalSign toDomain() {
        return VitalSign.builder()
                .patientId(patientId)
                .type(VitalSignType.valueOf(type))
                .value(value)
                .build();
    }
}
