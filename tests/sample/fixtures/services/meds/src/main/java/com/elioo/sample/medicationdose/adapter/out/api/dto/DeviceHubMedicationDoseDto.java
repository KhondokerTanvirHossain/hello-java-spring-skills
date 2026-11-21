package com.elioo.sample.medicationdose.adapter.out.api.dto;

import java.math.BigDecimal;

import com.elioo.sample.medicationdose.domain.MedicationDose;
import com.elioo.sample.medicationdose.domain.MedicationDoseType;

import lombok.Data;

/** Sample fixture: the remote service's shape, mapped to the domain at the edge. */
@Data
public class DeviceHubMedicationDoseDto {

    private String patientId;
    private String type;
    private BigDecimal value;

    public MedicationDose toDomain() {
        return MedicationDose.builder()
                .patientId(patientId)
                .type(MedicationDoseType.valueOf(type))
                .value(value)
                .build();
    }
}
