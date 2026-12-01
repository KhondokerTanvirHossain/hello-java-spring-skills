package com.elioo.sample.patient.domain;

import java.util.UUID;

/** Sample fixture: the owner the template slice resolves by identity. */
public record Patient(UUID id, String identity) {
}
