package com.elioo.sample.patient.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Sample fixture: the owner the template slice resolves by identity. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Patient {

    private String id;
    private String identity;
}
