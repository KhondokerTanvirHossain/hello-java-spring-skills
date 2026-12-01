package com.elioo.appointment.patient.application.port.in.dto.response;

import java.util.UUID;

/** What another slice learns about a patient: its id, nothing personal (decided: D16). */
public record PatientRefDto(UUID id) {
}
